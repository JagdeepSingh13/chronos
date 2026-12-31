package dev.chronos.jdbc;

import dev.chronos.engine.store.WorkflowStore.Invocation;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Ownership checks run inside the caller's transaction, using PostgreSQL time. */
final class TaskLeases {
    private final String owner = UUID.randomUUID().toString();
    private final long leaseMillis;
    private final JdbcTemplate jdbc;

    TaskLeases(JdbcTemplate jdbc, Duration duration) {
        this.jdbc = jdbc;
        leaseMillis = duration.toMillis();
        if (leaseMillis < 1) throw new IllegalArgumentException("Lease must last at least 1 ms");
    }

    record Claim(UUID id, int attempt, long generation) {}

    Optional<Claim> claim(UUID id, int index, String step) {
        return jdbc.query("""
                UPDATE chronos.workflow_task
                SET state='LEASED', owner=?, generation=generation+1, attempt=attempt+1,
                    lease_until=clock_timestamp()+? * interval '1 millisecond'
                WHERE run_id=? AND step_index=? AND step_id=?
                  AND state='READY' AND available_at <= clock_timestamp()
                RETURNING id, attempt, generation
                """, (rs, n) -> new Claim(rs.getObject("id", UUID.class), rs.getInt("attempt"),
                rs.getLong("generation")), owner, leaseMillis, id, index, step).stream().findFirst();
    }

    boolean renew(Invocation invocation) {
        var ctx = invocation.context();
        // One short update. Heartbeats never change the run revision or create history.
        return jdbc.update("""
                UPDATE chronos.workflow_task
                SET lease_until = clock_timestamp() + ? * interval '1 millisecond'
                WHERE id=? AND run_id=? AND step_id=? AND state='LEASED'
                  AND owner=? AND generation=? AND attempt=? AND lease_until > clock_timestamp()
                """, leaseMillis, ctx.operationId(), ctx.runId(), ctx.stepId(), owner,
                invocation.generation(), ctx.attempt()) == 1;
    }

    record Expired(UUID id, int attempt, boolean idempotent) {}

    // Recheck after locking the run since a heartbeat may have renewed the task.
    Optional<Expired> lockExpired(UUID id, int index, String step) {
        return jdbc.query("""
                SELECT id, attempt, idempotent FROM chronos.workflow_task
                WHERE run_id=? AND step_index=? AND step_id=?
                  AND state='LEASED' AND lease_until <= clock_timestamp() FOR UPDATE
                """, (rs, n) -> new Expired(rs.getObject("id", UUID.class), rs.getInt("attempt"),
                rs.getBoolean("idempotent")), id, index, step).stream().findFirst();
    }

    void expire(Expired task, boolean retry, String reason, long delay) {
        jdbc.update("""
                UPDATE chronos.workflow_task SET state=?, owner=NULL, lease_until=NULL, last_error=?, effect_unknown=true,
                    available_at=clock_timestamp() + ? * interval '1 millisecond'
                WHERE id=?
                """, retry ? "READY" : "BLOCKED", reason, delay, task.id());
    }

    // A stale claim must roll back the entire transaction, including the snapshot.
    void finish(Invocation invocation, int index, String state,
                String output, String error, long delayMillis, boolean unknown) {
        var context = invocation.context();
        int changed = jdbc.update("""
                UPDATE chronos.workflow_task SET state=?, output=?::jsonb, last_error=?, effect_unknown=?,
                    owner=NULL, lease_until=NULL, available_at=clock_timestamp()+? * interval '1 millisecond'
                WHERE id=? AND run_id=? AND step_index=? AND step_id=? AND state='LEASED'
                  AND owner=? AND generation=? AND attempt=? AND lease_until > clock_timestamp()
                """, state, output, error, unknown, delayMillis,
                context.operationId(), context.runId(), index, context.stepId(), owner,
                invocation.generation(), context.attempt());
        if (changed != 1) throw new IllegalStateException("Lost task ownership");
    }
}
