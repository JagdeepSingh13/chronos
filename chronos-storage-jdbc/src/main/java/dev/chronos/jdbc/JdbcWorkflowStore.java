package dev.chronos.jdbc;

import dev.chronos.api.ChronosClient.RunEvent;
import dev.chronos.api.StartRequest;
import dev.chronos.api.ActivityContext;
import dev.chronos.core.*;
import dev.chronos.engine.store.WorkflowStore;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

public final class JdbcWorkflowStore implements WorkflowStore {

    private final String owner = UUID.randomUUID().toString();
    private final long leaseMillis;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate queue;
    private final TransactionTemplate transaction;
    private final WorkflowRegistry registry;
    private final JsonMapper json = JsonMapper.builder().build();

    public JdbcWorkflowStore(DataSource source, WorkflowRegistry registry) {
        this(source, registry, Duration.ofMinutes(5));
    }

    public JdbcWorkflowStore(DataSource source, WorkflowRegistry registry, Duration leaseDuration) {
        leaseMillis = leaseDuration.toMillis();
        if (leaseMillis < 1) throw new IllegalArgumentException("Lease must last at least 1 ms");
        this.registry = registry;
        jdbc = new JdbcTemplate(source);
        queue = new NamedParameterJdbcTemplate(jdbc);
        transaction = new TransactionTemplate(new JdbcTransactionManager(source));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override
    public UUID start(StartRequest request) {
        var key = request.workflow();
        var input = encode(request.input());

        if (tooLarge(input)) 
            throw new IllegalArgumentException("Payload exceeds 64 KiB");

        return transaction.execute(tx -> {
            var id = UUID.randomUUID();
            var initial = new WorkflowRun(id.toString(), definition(key), 0);
            int inserted = jdbc.update("""
                    INSERT INTO chronos.workflow_run(id,name,definition_version,business_key,input,status)
                    VALUES (?,?,?,?,?::jsonb,?) ON CONFLICT (name,business_key) DO NOTHING
                    """, id, key.name(), key.version(), request.businessKey(), input, initial.status().name());

            if (inserted == 0) {
                // A fresh READ COMMITTED statement sees the winning concurrent insert.
                return jdbc.queryForObject("""
                        SELECT id, definition_version = ? AND input = ?::jsonb AS matches
                        FROM chronos.workflow_run WHERE name = ? AND business_key = ?
                        """, (rs, n) -> {
                    if (!rs.getBoolean("matches")) throw new IllegalArgumentException("Conflicting start request");
                    return rs.getObject("id", UUID.class);
                }, key.version(), input, key.name(), request.businessKey());
            }

            event(id, 0, "WORKFLOW_STARTED", null);
            schedule(id, initial);
            return id;
        });
    }

    @Override
    public Optional<WorkflowRun> find(UUID id) {
        return jdbc.query("SELECT * FROM chronos.workflow_run WHERE id = ?", this::snapshot, id)
                .stream().findFirst();
    }

    @Override
    public Optional<Map<String, String>> output(UUID id, String stepId) {
        return jdbc.query("""
                SELECT output FROM chronos.workflow_task
                WHERE run_id=? AND step_id=? AND direction='FORWARD' AND state='SUCCEEDED'
                  AND output IS NOT NULL AND output <> '{}'::jsonb
                """, (rs, n) -> decode(rs.getString(1)), id, stepId).stream().findFirst();
    }

    @Override
    public List<RunEvent> history(UUID id, long afterSequence, int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1 to 1000");
        return jdbc.query("""
                SELECT sequence, occurred_at, kind, step_id FROM chronos.run_event
                WHERE run_id = ? AND sequence > ? ORDER BY sequence LIMIT ?
                """, (rs, n) -> new RunEvent(rs.getLong("sequence"), rs.getTimestamp("occurred_at").toInstant(),
                rs.getString("kind"), Optional.ofNullable(rs.getString("step_id"))), id, afterSequence, limit);
    }

    @Override
    public Optional<Invocation> reserve(UUID id) {
        requireOutsideTransaction();
        return transaction.execute(tx -> reserveLocked(lock(id)));
    }

    @Override
    public Optional<Invocation> reserveNext(Set<WorkflowKey> supported) {
        requireOutsideTransaction();
        if (supported.isEmpty()) return Optional.empty();
        // Spring binds each pair as two parameters in the SQL IN list.
        var plans = supported.stream().map(key -> new Object[]{key.name(), key.version()}).toList();
        return transaction.execute(tx -> lockNext(plans).flatMap(this::reserveLocked));
    }

    private void requireOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Call tick or tickNext outside a host transaction");
        }
    }

    // Lock the run first, just like finish. Another caller can skip it and claim a different run.
    private Optional<WorkflowRun> lockNext(List<Object[]> plans) {
        return queue.query("""
                SELECT r.id, r.name, r.definition_version, r.next_index, r.revision, r.status, r.failure
                FROM chronos.workflow_task t
                JOIN chronos.workflow_run r ON r.id = t.run_id
                WHERE ((t.state = 'READY' AND t.available_at <= statement_timestamp())
                    OR (t.state = 'LEASED' AND t.lease_until <= statement_timestamp()))
                  AND r.status = 'ACTIVE' AND t.direction = 'FORWARD' AND t.step_index = r.next_index
                  AND (r.name, r.definition_version) IN (:plans)
                ORDER BY CASE WHEN t.state='LEASED' THEN t.lease_until ELSE t.available_at END, t.id
                LIMIT 1 FOR UPDATE OF r SKIP LOCKED
                """, Map.of("plans", plans), this::snapshot).stream().findFirst();
    }

    private Optional<Invocation> reserveLocked(WorkflowRun run) {
        var current = run.currentCall();
        if (current.isEmpty()) return Optional.empty();
        var call = current.get();
        var id = UUID.fromString(run.id());
        var claim = claim(id, run.nextIndex(), call.id());
        if (claim.isEmpty()) {
            // Recovery may park the run or schedule a future retry without invoking Java.
            var recovered = recoverExpired(id, run, call);
            if (recovered.isEmpty()) return Optional.empty();
            run = recovered.get();
            claim = claim(id, run.nextIndex(), call.id());
            if (claim.isEmpty()) return Optional.empty();
        }

        var task = claim.get();
        var context = new ActivityContext(id, call.id(), task.id(), task.attempt(),
                input(id), previousOutputs(id, run.nextIndex()));
        long revision = run.revision() + 1;
        jdbc.update("UPDATE chronos.workflow_run SET revision=?,updated_at=clock_timestamp() WHERE id=?",
                revision, id);
        event(id, revision, "TASK_CLAIMED", call.id());
        return Optional.of(new Invocation(call.handler(), context, revision, task.generation()));
    }

    private record Expired(UUID id, int attempt, boolean idempotent) {}

    // The run is locked. Lock and recheck the task too, since a heartbeat may have renewed it.
    private Optional<WorkflowRun> recoverExpired(UUID id, WorkflowRun run, StepSpec.Call call) {
        var expired = jdbc.query("""
                SELECT id, attempt, idempotent FROM chronos.workflow_task
                WHERE run_id=? AND step_index=? AND step_id=? AND direction='FORWARD'
                  AND state='LEASED' AND lease_until <= clock_timestamp() FOR UPDATE
                """, (rs, n) -> new Expired(rs.getObject("id", UUID.class), rs.getInt("attempt"),
                rs.getBoolean("idempotent")), id, run.nextIndex(), call.id()).stream().findFirst();
        if (expired.isEmpty()) return Optional.empty();

        var task = expired.get();
        var next = run.leaseExpired(task.attempt(), task.idempotent());
        boolean retry = next.status() == WorkflowStatus.ACTIVE;
        long delay = retry ? call.retry().delayMillis(task.attempt()) : 0;
        jdbc.update("""
                UPDATE chronos.workflow_task SET state=?, owner=NULL, lease_until=NULL, last_error=?,
                    available_at=clock_timestamp() + ? * interval '1 millisecond'
                WHERE id=?
                """, retry ? "READY" : "BLOCKED", next.failureReason().orElse("Lease expired"), delay, task.id());
        saveSnapshot(id, next);
        event(id, next.revision(), retry ? "LEASE_RETRY_SCHEDULED" : "LEASE_REVIEW", call.id());
        return retry && delay == 0 ? Optional.of(next) : Optional.empty();
    }

    private record Claim(UUID id, int attempt, long generation) {}

    private Optional<Claim> claim(UUID id, int index, String step) {
        return jdbc.query("""
                UPDATE chronos.workflow_task
                SET state='LEASED', owner=?, generation=generation+1, attempt=attempt+1,
                    lease_until=clock_timestamp()+? * interval '1 millisecond'
                WHERE run_id=? AND step_index=? AND step_id=? AND direction='FORWARD'
                  AND state='READY' AND available_at <= clock_timestamp()
                RETURNING id, attempt, generation
                """, (rs, n) -> new Claim(rs.getObject("id", UUID.class), rs.getInt("attempt"),
                rs.getLong("generation")), owner, leaseMillis, id, index, step).stream().findFirst();
    }

    @Override
    public boolean renew(Invocation invocation) {
        var ctx = invocation.context();
        // One short update. Heartbeats never change the run revision or create history.
        return transaction.execute(tx -> jdbc.update("""
                UPDATE chronos.workflow_task
                SET lease_until = clock_timestamp() + ? * interval '1 millisecond'
                WHERE id=? AND run_id=? AND step_id=? AND direction='FORWARD' AND state='LEASED'
                  AND owner=? AND generation=? AND attempt=? AND lease_until > clock_timestamp()
                """, leaseMillis, ctx.operationId(), ctx.runId(), ctx.stepId(), owner,
                invocation.generation(), ctx.attempt()) == 1);
    }

    private Map<String, String> input(UUID id) {
        return jdbc.queryForObject("SELECT input FROM chronos.workflow_run WHERE id=?",
                (rs, n) -> decode(rs.getString(1)), id);
    }

    private Map<String, Map<String, String>> previousOutputs(UUID id, int index) {
        var outputs = new HashMap<String, Map<String, String>>();

        jdbc.query("""
                SELECT step_id,output FROM chronos.workflow_task
                WHERE run_id=? AND direction='FORWARD' AND state='SUCCEEDED' AND step_index < ?
                """, rs -> { outputs.put(rs.getString(1), decode(rs.getString(2))); }, id, index);
                
        return outputs;
    }

    private Map<String, String> decode(String value) {
        return json.readValue(value, new TypeReference<Map<String, String>>() {});
    }

    private WorkflowRun lock(UUID id) {
        return jdbc.queryForObject("SELECT * FROM chronos.workflow_run WHERE id=? FOR UPDATE", this::snapshot, id);
    }

    @Override
    public WorkflowRun finish(Invocation invocation, StepOutcome outcome) {
        if (outcome instanceof StepOutcome.Success success) {
            String output = encode(success.output());
            if (!tooLarge(output)) return commit(invocation, success, output);
            // The handler already ran. Do not leave a permanent lease or repeat its effects.
            outcome = new StepOutcome.Failure(success.step(), "Output exceeds 64 KiB", StepOutcome.Kind.UNCERTAIN);
        }
        return commit(invocation, outcome, null);
    }

    private WorkflowRun commit(Invocation invocation, StepOutcome outcome, String output) {
        var context = invocation.context();
        var id = context.runId();
        return transaction.execute(tx -> {
            var run = lock(id);
            if (run.revision() != invocation.revision()) throw new IllegalStateException("Stale revision");
            var next = run.apply(outcome, context.attempt());
            saveSnapshot(id, next);
            String step = context.stepId();
            if (outcome instanceof StepOutcome.Success) {
                updateTask(invocation, run, "SUCCEEDED", output, null, 0);
                event(id, next.revision(), "STEP_SUCCEEDED", step);
                schedule(id, next);
            } else {
                var failure = (StepOutcome.Failure) outcome;
                String state = switch (next.status()) {
                    case ACTIVE -> "READY";
                    case REVIEW -> "BLOCKED";
                    default -> "FAILED";
                };
                long delay = state.equals("READY") ? run.currentCall().orElseThrow().retry().delayMillis(context.attempt()) : 0;
                updateTask(invocation, run, state, null, failure.reason(), delay);
                event(id, next.revision(), state.equals("READY") ? "RETRY_SCHEDULED" : "STEP_" + state, step);
            }
            return next;
        });
    }

    private void saveSnapshot(UUID id, WorkflowRun next) {
        jdbc.update("""
                UPDATE chronos.workflow_run SET next_index=?,revision=?,status=?,failure=?,
                    updated_at=clock_timestamp() WHERE id=?
                """, next.nextIndex(), next.revision(), next.status().name(),
                next.failureReason().orElse(null), id);
    }

    // A stale claim must roll back the entire transaction, including the snapshot.
    private void updateTask(Invocation invocation, WorkflowRun run, String state,
                            String output, String error, long delayMillis) {
        var context = invocation.context();
        int changed = jdbc.update("""
                UPDATE chronos.workflow_task SET state=?, output=?::jsonb, last_error=?,
                    owner=NULL, lease_until=NULL, available_at=clock_timestamp()+? * interval '1 millisecond'
                WHERE id=? AND run_id=? AND step_index=? AND step_id=? AND direction='FORWARD' AND state='LEASED'
                  AND owner=? AND generation=? AND attempt=? AND lease_until > clock_timestamp()
                """, state, output, error, delayMillis,
                context.operationId(), context.runId(), run.nextIndex(), context.stepId(), owner,
                invocation.generation(), context.attempt());
        if (changed != 1) throw new IllegalStateException("Lost task ownership");
    }

    private WorkflowDefinition definition(WorkflowKey key) {
        return registry.find(key).orElseThrow(() -> new IllegalStateException("Unavailable plan: " + key));
    }

    private WorkflowRun snapshot(ResultSet rs, int row) throws SQLException {
        var key = new WorkflowKey(rs.getString("name"), rs.getInt("definition_version"));
        return new WorkflowRun(rs.getString("id"), definition(key), rs.getInt("next_index"),
                rs.getLong("revision"), WorkflowStatus.valueOf(rs.getString("status")),
                Optional.ofNullable(rs.getString("failure")));
    }

    private void event(UUID id, long revision, String kind, String step) {
        jdbc.update("INSERT INTO chronos.run_event(run_id,sequence,kind,step_id) VALUES (?,?,?,?)",
                id, revision, kind, step);
    }

    private void schedule(UUID id, WorkflowRun run) {
        if (run.isComplete()) return;
        int index = run.nextIndex();
        switch (run.definition().steps().get(index)) {
            case StepSpec.Call call -> jdbc.update("""
                    INSERT INTO chronos.workflow_task(id,run_id,step_index,step_id,state,idempotent)
                    VALUES (?,?,?,?,'READY',?)
                    """, UUID.randomUUID(), id, index, call.id(), call.retry().idempotent());
            case StepSpec.Wait wait -> jdbc.update("""
                    INSERT INTO chronos.workflow_wait(run_id,step_index,signal_key,due_at,state)
                    VALUES (?,?,?,clock_timestamp() + ? * interval '1 millisecond','OPEN')
                    """, id, index, wait.signal(), Math.max(1L, wait.timeout().toMillis()));
        }
    }

    private String encode(Map<String, String> values) {
        return json.writeValueAsString(values);
    }

    private boolean tooLarge(String payload) {
        return payload.getBytes(StandardCharsets.UTF_8).length > 65536;
    }

}
