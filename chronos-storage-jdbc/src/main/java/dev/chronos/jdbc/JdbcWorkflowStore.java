package dev.chronos.jdbc;

import dev.chronos.api.ChronosClient.RunEvent;
import dev.chronos.api.StartRequest;
import dev.chronos.core.*;
import dev.chronos.engine.store.WorkflowStore;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

public final class JdbcWorkflowStore implements WorkflowStore {

    private final JdbcTemplate jdbc;

    private final TransactionTemplate transaction;

    private final WorkflowRegistry registry;
    
    private final JsonMapper json = JsonMapper.builder().build();

    public JdbcWorkflowStore(DataSource source, WorkflowRegistry registry) {
        this.registry = registry;
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new JdbcTransactionManager(source));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override
    public UUID start(StartRequest request) {
        var key = request.workflow();
        var input = encode(request.input());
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
    public List<RunEvent> history(UUID id, long afterSequence, int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1 to 1000");
        return jdbc.query("""
                SELECT sequence, occurred_at, kind, step_id FROM chronos.run_event
                WHERE run_id = ? AND sequence > ? ORDER BY sequence LIMIT ?
                """, (rs, n) -> new RunEvent(rs.getLong("sequence"), rs.getTimestamp("occurred_at").toInstant(),
                rs.getString("kind"), Optional.ofNullable(rs.getString("step_id"))), id, afterSequence, limit);
    }

    /** Synchronous execution only. A leased task needs separate ownership checks. */
    @Override
    public WorkflowRun completeReady(UUID id, long expectedRevision, StepOutcome.Success result) {
        var output = encode(result.output());
        return transaction.execute(tx -> {
            var current = jdbc.queryForObject("SELECT * FROM chronos.workflow_run WHERE id = ? FOR UPDATE",
                    this::snapshot, id);
            if (current.revision() != expectedRevision) throw new IllegalStateException("Stale revision");
            var next = current.apply(result);
            int changed = jdbc.update("""
                    UPDATE chronos.workflow_task SET state='SUCCEEDED', output=?::jsonb, attempt=attempt+1
                    WHERE run_id=? AND step_index=? AND step_id=? AND direction='FORWARD'
                      AND state='READY' AND available_at <= clock_timestamp()
                    """, output, id, current.nextIndex(), result.step());
            if (changed != 1) throw new IllegalStateException("No matching ready task");
            jdbc.update("""
                    UPDATE chronos.workflow_run SET next_index=?, revision=?, status=?, updated_at=clock_timestamp()
                    WHERE id=?
                    """, next.nextIndex(), next.revision(), next.status().name(), id);
            event(id, next.revision(), "STEP_SUCCEEDED", result.step());
            schedule(id, next);
            return next;
        });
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
                    INSERT INTO chronos.workflow_task(id,run_id,step_index,step_id,state)
                    VALUES (?,?,?,?,'READY')
                    """, UUID.randomUUID(), id, index, call.id());
            case StepSpec.Wait wait -> jdbc.update("""
                    INSERT INTO chronos.workflow_wait(run_id,step_index,signal_key,due_at,state)
                    VALUES (?,?,?,clock_timestamp() + ? * interval '1 millisecond','OPEN')
                    """, id, index, wait.signal(), Math.max(1L, wait.timeout().toMillis()));
        }
    }

    private String encode(Map<String, String> values) {
        String payload = json.writeValueAsString(values);
        if (payload.getBytes(StandardCharsets.UTF_8).length > 65536) {
            throw new IllegalArgumentException("Payload exceeds 64 KiB");
        }
        return payload;
    }

}
