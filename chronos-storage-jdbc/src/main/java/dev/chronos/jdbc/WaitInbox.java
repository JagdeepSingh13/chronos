package dev.chronos.jdbc;

import dev.chronos.api.SignalDisposition;
import dev.chronos.core.StepSpec;
import dev.chronos.core.WorkflowRun;
import dev.chronos.core.WorkflowStatus;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Called only inside a transaction holding the run lock. The database clock orders delivery and timeout. */
final class WaitInbox {

    private final JdbcTemplate db;

    WaitInbox(JdbcTemplate db) { this.db = db; }

    boolean accept(UUID id, WorkflowRun run, String key, String delivery, String payload) {
        if (key.isBlank() || delivery.isBlank()) 
                throw new IllegalArgumentException("Missing signal or delivery ID");
        
        boolean pending = (run.status() == WorkflowStatus.ACTIVE || run.status() == WorkflowStatus.WAITING
                || (run.status() == WorkflowStatus.REVIEW && run.terminalTarget() == null))
                && run.definition().steps().stream().skip(run.nextIndex())
                .anyMatch(step -> step instanceof StepSpec.Wait wait && key.equals(wait.signal()));

        int inserted = db.update("""
                INSERT INTO chronos.run_signal(run_id,delivery_id,signal_key,payload,received_at,disposition)
                VALUES (?,?,?,?::jsonb,clock_timestamp(),?) ON CONFLICT DO NOTHING
                """, id, delivery, key, payload, pending ? "BUFFERED" : "LATE");

        if (inserted == 0 && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT signal_key=? AND payload=?::jsonb FROM chronos.run_signal
                WHERE run_id=? AND delivery_id=?
                """, Boolean.class, key, payload, id, delivery))
        ) {
            throw new IllegalArgumentException("Conflicting signal delivery");
        }
        return inserted == 1;
    }

    SignalDisposition disposition(UUID id, String delivery) {
        return db.queryForObject("""
                SELECT disposition FROM chronos.run_signal WHERE run_id=? AND delivery_id=?
                """, (rs, n) -> SignalDisposition.valueOf(rs.getString(1)), id, delivery);
    }

    void open(UUID id, int index, StepSpec.Wait wait) {
        db.update("""
                INSERT INTO chronos.workflow_wait(run_id,step_index,step_id,signal_key,due_at,state)
                VALUES (?,?,?,?,clock_timestamp() + ? * interval '1 millisecond','OPEN')
                """, id, index, wait.id(), wait.signal(), wait.timeout().toMillis());
    }

    enum Resolution { SIGNAL, DEADLINE }

    /** A signal accepted before the deadline wins even if the worker polls after it. */

    Optional<Resolution> closeIfReady(UUID id, int index, StepSpec.Wait wait) {
        var match = db.query("""
                SELECT s.delivery_id FROM chronos.workflow_wait w
                JOIN chronos.run_signal s ON s.run_id=w.run_id AND s.signal_key=w.signal_key
                WHERE w.run_id=? AND w.step_index=? AND w.state='OPEN'
                  AND s.disposition='BUFFERED' AND s.received_at < w.due_at
                ORDER BY s.received_at,s.delivery_id LIMIT 1
                """, (rs, n) -> rs.getString(1), id, index).stream().findFirst();

        boolean timeout = match.isEmpty();
        int closed = db.update("""
                UPDATE chronos.workflow_wait SET state=?, consumed_delivery_id=?,step_id=?
                WHERE run_id=? AND step_index=? AND state='OPEN' AND (? OR due_at<=clock_timestamp())
                """, timeout ? "TIMED_OUT" : "SIGNALED", match.orElse(null), wait.id(), id, index, !timeout);
        if (closed == 0) 
                return Optional.empty();

        match.ifPresent(delivery -> db.update("""
                UPDATE chronos.run_signal SET disposition='CONSUMED' WHERE run_id=? AND delivery_id=?
                """, id, delivery));

        if (timeout && wait.signal() != null) {
            db.update("""
                    UPDATE chronos.run_signal SET disposition='LATE'
                    WHERE run_id=? AND signal_key=? AND disposition='BUFFERED'
                    """, id, wait.signal());
        }
        return Optional.of(timeout ? Resolution.DEADLINE : Resolution.SIGNAL);
    }

}
