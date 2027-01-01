package dev.chronos.jdbc;

import dev.chronos.api.ChronosClient.RunEvent;
import dev.chronos.api.StartRequest;
import dev.chronos.api.SignalDisposition;
import dev.chronos.api.ReviewDecision;
import dev.chronos.api.WorkflowOperator.BlockedTask;
import dev.chronos.api.WorkflowOperator.Direction;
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
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

public final class JdbcWorkflowStore implements WorkflowStore {

    private final TaskLeases leases;
    private final JdbcTemplate jdbc;
    private final WaitInbox inbox;
    private final TransactionTemplate transaction;
    private final TransactionTemplate enlistedCommand;
    private final WorkflowRegistry registry;
    private final Map<WorkflowKey, String> plans = new java.util.concurrent.ConcurrentHashMap<>();
    private final JsonMapper json = JsonMapper.builder().build();

    public JdbcWorkflowStore(DataSource source, WorkflowRegistry registry) {
        this(source, registry, Duration.ofMinutes(5));
    }

    public JdbcWorkflowStore(DataSource source, WorkflowRegistry registry, Duration leaseDuration) {
        this.registry = registry;
        jdbc = new JdbcTemplate(source);
        leases = new TaskLeases(jdbc, leaseDuration);
        inbox = new WaitInbox(jdbc);
        var manager = new JdbcTransactionManager(source);
        manager.setValidateExistingTransaction(true);
        // Never silently open a second transaction when the host is using another DataSource.
        enlistedCommand = new TransactionTemplate(manager);
        enlistedCommand.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    // Join the caller's write or commit a standalone command before returning.
    // MANDATORY also rejects a transaction bound to a different DataSource.
    private TransactionTemplate command() {
        return TransactionSynchronizationManager.isActualTransactionActive() ? enlistedCommand : transaction;
    }

    @Override
    public UUID start(StartRequest request) {
        var key = request.workflow();
        var input = encode(request.input());

        if (tooLarge(input))
            throw new IllegalArgumentException("Payload exceeds 64 KiB");

        return command().execute(tx -> {
            var id = UUID.randomUUID();
            var initial = new WorkflowRun(id.toString(), definition(key), 0);
            var pinnedPlan = plan(initial.definition());
            int inserted = jdbc.update("""
                    INSERT INTO chronos.workflow_run(id,name,definition_version,business_key,input,status,plan)
                    VALUES (?,?,?,?,?::jsonb,?,?::jsonb) ON CONFLICT (name,business_key) DO NOTHING
                    """, id, key.name(), key.version(), request.businessKey(), input, initial.status().name(), pinnedPlan);

            if (inserted == 0) {
                // A fresh READ COMMITTED statement sees the winning concurrent insert.
                return jdbc.queryForObject("""
                        SELECT id, definition_version = ? AND input = ?::jsonb AND (plan IS NULL OR plan=?::jsonb) AS matches
                        FROM chronos.workflow_run WHERE name = ? AND business_key = ?
                        """, (rs, n) -> {
                    if (!rs.getBoolean("matches")) throw new IllegalArgumentException("Conflicting start request");
                    return rs.getObject("id", UUID.class);
                }, key.version(), input, pinnedPlan, key.name(), request.businessKey());
            }

            event(id, 0, "WORKFLOW_STARTED", null);
            schedule(id, initial, false);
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
                SELECT sequence, occurred_at, kind, step_id, detail FROM chronos.run_event
                WHERE run_id = ? AND sequence > ? ORDER BY sequence LIMIT ?
                """, (rs, n) -> new RunEvent(rs.getLong("sequence"), rs.getTimestamp("occurred_at").toInstant(),
                rs.getString("kind"), Optional.ofNullable(rs.getString("step_id")),
                rs.getString("detail") == null ? Map.of() : decode(rs.getString("detail"))), id, afterSequence, limit);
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
        // Only claim runs with a compatible pinned plan.
        var plans = supported.stream().map(key -> new Object[]{key.name(), key.version(),
                plan(definition(key))}).toList();
        return transaction.execute(tx -> lockNext(plans).flatMap(this::reserveLocked));
    }

    private void requireOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Call tick or tickNext outside a host transaction");
        }
    }

    // Lock the run first, just like finish. Another caller can skip it and claim a different run.
    private Optional<WorkflowRun> lockNext(List<Object[]> plans) {
        String rows = String.join(",", Collections.nCopies(plans.size(), "(?,?,?::jsonb)"));
        var parameters = plans.stream().flatMap(Arrays::stream).toArray();
        return jdbc.query("""
                WITH supported(name,version,plan) AS (VALUES %s),
                due AS (
                    SELECT run_id, available_at AS deadline FROM chronos.workflow_task WHERE state='READY'
                    UNION ALL SELECT run_id,lease_until FROM chronos.workflow_task WHERE state='LEASED'
                    UNION ALL SELECT run_id,due_at FROM chronos.workflow_wait WHERE state='OPEN'
                )
                SELECT r.* FROM due JOIN chronos.workflow_run r ON r.id=due.run_id
                JOIN supported p ON p.name=r.name AND p.version=r.definition_version
                    AND (r.plan IS NULL OR p.plan=r.plan)
                WHERE due.deadline<=statement_timestamp()
                  AND r.status IN ('ACTIVE','WAITING','CANCELLING','COMPENSATING')
                ORDER BY due.deadline, r.id LIMIT 1 FOR UPDATE OF r SKIP LOCKED
                """.formatted(rows), this::snapshot, parameters).stream().findFirst();
    }

    private Optional<Invocation> reserveLocked(WorkflowRun run) {
        if (run.status() == WorkflowStatus.WAITING)
            run = schedule(UUID.fromString(run.id()), run, true);
        var current = run.currentCall();
        if (current.isEmpty()) return Optional.empty();
        var call = current.get();
        var id = UUID.fromString(run.id());
        if (run.status() == WorkflowStatus.CANCELLING) {
            recoverExpired(id, run, call);
            return Optional.empty();
        }
        var claim = leases.claim(id, run.nextIndex(), call.id());
        if (claim.isEmpty()) {
            // Recovery may park the run or schedule a future retry without invoking Java.
            var recovered = recoverExpired(id, run, call);
            if (recovered.isEmpty()) return Optional.empty();
            run = recovered.get();
            claim = leases.claim(id, run.nextIndex(), call.id());
            if (claim.isEmpty()) return Optional.empty();
        }

        var task = claim.get();
        var context = new ActivityContext(id, call.id(), task.id(), task.attempt(),
                input(id), previousOutputs(id, run.status() == WorkflowStatus.COMPENSATING ? Integer.MAX_VALUE : run.nextIndex()));
        long revision = run.revision() + 1;
        jdbc.update("UPDATE chronos.workflow_run SET revision=?,updated_at=clock_timestamp() WHERE id=?",
                revision, id);
        event(id, revision, "TASK_CLAIMED", call.id());
        return Optional.of(new Invocation(call.handler(), context, revision, task.generation()));
    }

    private Optional<WorkflowRun> recoverExpired(UUID id, WorkflowRun run, StepSpec.Call call) {
        var expired = leases.lockExpired(id, run.nextIndex(), call.id());
        if (expired.isEmpty()) return Optional.empty();

        var task = expired.get();
        var next = run.leaseExpired(task.attempt(), task.idempotent());
        boolean retry = next.status() != WorkflowStatus.REVIEW;
        long delay = retry ? call.retry().delayMillis(task.attempt()) : 0;
        jdbc.update("""
                UPDATE chronos.workflow_task SET state=?, owner=NULL, lease_until=NULL, last_error=?, effect_unknown=true,
                    available_at=clock_timestamp() + ? * interval '1 millisecond'
                WHERE id=?
                """, retry ? "READY" : "BLOCKED", next.failureReason().orElse("Lease expired"), delay, task.id());
        saveSnapshot(id, next);
        event(id, next.revision(), retry ? "LEASE_RETRY_SCHEDULED" : "LEASE_REVIEW", call.id());
        return retry && delay == 0 ? Optional.of(next) : Optional.empty();
    }

    @Override
    public boolean renew(Invocation invocation) {
        return transaction.execute(tx -> leases.renew(invocation));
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
                UNION ALL
                SELECT w.step_id,s.payload FROM chronos.workflow_wait w
                JOIN chronos.run_signal s ON s.run_id=w.run_id AND s.delivery_id=w.consumed_delivery_id
                WHERE w.run_id=? AND w.state='SIGNALED' AND w.step_index < ?
                """, rs -> { outputs.put(rs.getString(1), decode(rs.getString(2))); }, id, index, id, index);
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
            long expected = invocation.revision() + (run.status() == WorkflowStatus.CANCELLING ? 1 : 0);
            if (run.revision() != expected) throw new IllegalStateException("Stale revision");
            boolean unknown = outcome instanceof StepOutcome.Failure && context.attempt() > 1
                    && Boolean.TRUE.equals(jdbc.queryForObject(
                            "SELECT effect_unknown FROM chronos.workflow_task WHERE id=?", Boolean.class, context.operationId()));
            var next = run.apply(outcome, context.attempt(), unknown);
            saveSnapshot(id, next);
            String step = context.stepId();
            if (outcome instanceof StepOutcome.Success) {
                leases.finish(invocation, run.nextIndex(), "SUCCEEDED", output, null, 0, false);
                event(id, next.revision(), "STEP_SUCCEEDED", step);
                return schedule(id, next, false);
            } else {
                var failure = (StepOutcome.Failure) outcome;
                String state = switch (next.status()) {
                    case ACTIVE -> "READY";
                    case COMPENSATING -> run.status() == WorkflowStatus.COMPENSATING ? "READY" : "FAILED";
                    case REVIEW -> "BLOCKED";
                    default -> "FAILED";
                };
                long delay = state.equals("READY") ? run.currentCall().orElseThrow().retry().delayMillis(context.attempt()) : 0;
                leases.finish(invocation, run.nextIndex(), state, null, failure.reason(), delay,
                        unknown || failure.kind() == StepOutcome.Kind.RETRYABLE_UNKNOWN
                                || failure.kind() == StepOutcome.Kind.UNCERTAIN);
                event(id, next.revision(), state.equals("READY") ? "RETRY_SCHEDULED" : "STEP_" + state, step);
                if (state.equals("FAILED")) return schedule(id, next, false);
            }
            return next;
        });
    }

    private void saveSnapshot(UUID id, WorkflowRun next) {
        jdbc.update("""
                UPDATE chronos.workflow_run SET next_index=?,revision=?,status=?,failure=?,terminal_target=?,
                    original_failure=CASE WHEN ? THEN COALESCE(original_failure, ?) ELSE original_failure END,
                    updated_at=clock_timestamp() WHERE id=?
                """, next.nextIndex(), next.revision(), next.status().name(),
                next.failureReason().orElse(null), next.terminalTarget() == null ? null : next.terminalTarget().name(),
                next.status() == WorkflowStatus.COMPENSATING && next.terminalTarget() == WorkflowStatus.FAILED,
                next.failureReason().orElse(null), id);
    }

    private WorkflowDefinition definition(WorkflowKey key) {
        return registry.find(key).orElseThrow(() -> new IllegalStateException("Unavailable plan: " + key));
    }

    private String plan(WorkflowDefinition definition) {
        return plans.computeIfAbsent(definition.key(), ignored -> json.writeValueAsString(definition.steps()));
    }

    private WorkflowRun snapshot(ResultSet rs, int row) throws SQLException {
        var key = new WorkflowKey(rs.getString("name"), rs.getInt("definition_version"));
        var definition = definition(key);
        String stored = rs.getString("plan");
        if (stored != null && !json.readTree(stored).equals(json.readTree(plan(definition))))
            throw new IllegalStateException("Incompatible pinned plan: " + key);
        String target = rs.getString("terminal_target");
        return new WorkflowRun(rs.getString("id"), definition, rs.getInt("next_index"),
                rs.getLong("revision"), WorkflowStatus.valueOf(rs.getString("status")),
                Optional.ofNullable(rs.getString("failure")), target == null ? null : WorkflowStatus.valueOf(target));
    }

    private void event(UUID id, long revision, String kind, String step) {
        jdbc.update("INSERT INTO chronos.run_event(run_id,sequence,kind,step_id) VALUES (?,?,?,?)",
                id, revision, kind, step);
    }

    // Resolve consecutive buffered waits in the same commit. Never hold a worker while waiting.
    private WorkflowRun schedule(UUID id, WorkflowRun run, boolean alreadyOpen) {
        while (run.status() == WorkflowStatus.WAITING) {
            var wait = (StepSpec.Wait) run.definition().steps().get(run.nextIndex());
            if (!alreadyOpen) inbox.open(id, run.nextIndex(), wait);
            var resolution = inbox.closeIfReady(id, run.nextIndex(), wait);
            if (resolution.isEmpty()) return run;
            boolean timeout = resolution.get() == WaitInbox.Resolution.DEADLINE;
            run = run.resume(timeout);
            saveSnapshot(id, run);
            String kind = wait.signal() == null ? "TIMER_FIRED" : timeout ? "WAIT_TIMED_OUT" : "SIGNAL_CONSUMED";
            event(id, run.revision(), kind, wait.id());
            alreadyOpen = false;
        }
        if (run.status() != WorkflowStatus.ACTIVE) {
            jdbc.update("UPDATE chronos.run_signal SET disposition='LATE' WHERE run_id=? AND disposition='BUFFERED'", id);
        }
        if (run.status() == WorkflowStatus.ACTIVE || run.status() == WorkflowStatus.COMPENSATING) {
            var call = run.currentCall().orElseThrow();
            jdbc.update("""
                    INSERT INTO chronos.workflow_task(id,run_id,step_index,step_id,direction,state,idempotent)
                    VALUES (?,?,?,?,?,'READY',?)
                    """, UUID.randomUUID(), id, run.nextIndex(), call.id(),
                    run.status() == WorkflowStatus.ACTIVE ? "FORWARD" : "COMPENSATE", call.retry().idempotent());
        }
        return run;
    }

    @Override
    public SignalDisposition signal(UUID id, String signal, String deliveryId, Map<String, String> payload) {
        String input = encode(Map.copyOf(payload));
        if (tooLarge(input)) throw new IllegalArgumentException("Signal exceeds 64 KiB");
        return command().execute(tx -> {
            var run = lock(id);
            if (!inbox.accept(id, run, signal, deliveryId, input)) return SignalDisposition.DUPLICATE;
            if (run.status() == WorkflowStatus.WAITING) schedule(id, run, true);
            return inbox.disposition(id, deliveryId);
        });
    }

    @Override
    public void cancel(UUID id, String requestId) {
        if (requestId.isBlank()) throw new IllegalArgumentException("Missing cancellation request ID");
        command().executeWithoutResult(tx -> {
            var run = lock(id);
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM chronos.run_event
                    WHERE run_id=? AND kind='CANCEL_REQUESTED' AND request_id=?)
                    """, Boolean.class, id, requestId))) return;
            if (run.status() != WorkflowStatus.ACTIVE && run.status() != WorkflowStatus.WAITING)
                throw new IllegalStateException("Cannot cancel " + run.status());
            var pending = WorkflowRun.PendingWork.NONE;
            if (run.status() == WorkflowStatus.ACTIVE) {
                // A retry can follow a lost response. Never discard an attempted task as untouched.
                pending = jdbc.queryForObject("""
                        UPDATE chronos.workflow_task SET state=CASE
                            WHEN state='LEASED' THEN 'LEASED'
                            WHEN attempt>0 THEN 'BLOCKED' ELSE 'CANCELLED' END
                        WHERE run_id=? AND direction='FORWARD' AND state IN ('READY','LEASED')
                        RETURNING state
                        """, (rs, n) -> switch (rs.getString(1)) {
                            case "LEASED" -> WorkflowRun.PendingWork.LEASED;
                            case "BLOCKED" -> WorkflowRun.PendingWork.UNCONFIRMED;
                            default -> WorkflowRun.PendingWork.NONE;
                        }, id);
            }
            var next = run.cancel(pending);
            jdbc.update("UPDATE chronos.workflow_wait SET state='CANCELLED' WHERE run_id=? AND state='OPEN'", id);
            saveSnapshot(id, next);
            jdbc.update("""
                    INSERT INTO chronos.run_event(run_id,sequence,kind,request_id) VALUES (?,?,'CANCEL_REQUESTED',?)
                    """, id, next.revision(), requestId);
            schedule(id, next, false);
        });
    }

    @Override
    public Optional<ReviewTarget> reviewTarget(UUID id) {
        return jdbc.query("""
                SELECT r.*, t.id AS operation_id, t.step_id, t.direction
                FROM chronos.workflow_run r JOIN chronos.workflow_task t
                  ON t.run_id=r.id AND t.step_index=r.next_index
                WHERE r.id=? AND r.status='REVIEW' AND t.state='BLOCKED'
                """, (rs, n) -> {
            var run = snapshot(rs, n);
            var direction = Direction.valueOf(rs.getString("direction"));
            var call = (StepSpec.Call) run.definition().steps().get(run.nextIndex());
            if (direction == Direction.COMPENSATE) call = call.compensation();
            if (call == null || !call.id().equals(rs.getString("step_id")))
                throw new IllegalStateException("Blocked task conflicts with pinned plan");
            var task = new BlockedTask(rs.getObject("operation_id", UUID.class), call.id(), direction, run.revision(),
                    Optional.ofNullable(rs.getString("original_failure")));
            return new ReviewTarget(task, call.handler(), !call.binding().isEmpty());
        }, id).stream().findFirst();
    }

    @Override
    public void resolve(UUID id, ReviewDecision decision, BlockedTask expected) {
        var evidence = encode(Map.of("operator", decision.operator(), "evidence", decision.evidence(),
                "result", decision.result().name()));
        if (tooLarge(evidence)) throw new IllegalArgumentException("Review evidence exceeds 64 KiB");
        String output = encode(decision.output());
        if (tooLarge(output)) throw new IllegalArgumentException("Output exceeds 64 KiB");
        command().executeWithoutResult(tx -> {
            var run = lock(id);
            if (run.status() != WorkflowStatus.REVIEW || run.revision() != decision.revision())
                throw new IllegalStateException("Stale review decision");
            boolean success = decision.result() == ReviewDecision.Result.CONFIRMED_SUCCESS;
            int updated = jdbc.update("""
                    UPDATE chronos.workflow_task SET state=?, output=?::jsonb, effect_unknown=false
                    WHERE run_id=? AND state='BLOCKED' AND id=? AND step_id=? AND direction=? AND step_index=?
                    """, success ? "SUCCEEDED" : "FAILED", success ? output : null, id, expected.operationId(),
                    expected.stepId(), expected.direction().name(), run.nextIndex());
            if (updated != 1 || expected.revision() != run.revision()) throw new IllegalStateException("Stale review task");
            var next = run.resolve(success, expected.direction() == Direction.COMPENSATE, expected.originalFailure().orElse(null));
            saveSnapshot(id, next);
            jdbc.update("""
                    INSERT INTO chronos.run_event(run_id,sequence,kind,step_id,detail)
                    VALUES (?,?,'REVIEW_RESOLVED',?,?::jsonb)
                    """, id, next.revision(), expected.stepId(), evidence);
            schedule(id, next, false);
        });
    }

    private String encode(Map<String, String> values) {
        return json.writeValueAsString(values);
    }

    static boolean tooLarge(String payload) {
        return payload.getBytes(StandardCharsets.UTF_8).length > 65536;
    }

}
