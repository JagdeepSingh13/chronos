package dev.chronos.jdbc;

import dev.chronos.api.StartRequest;
import dev.chronos.core.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class PostgresStoreTest {
    private static final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:55432/chronos", "chronos", System.getenv("CHRONOS_DB_PASSWORD"));
    private static final WorkflowDefinition plan = new WorkflowDefinition("D", List.of("A", "B"));
    private static final WorkflowDefinition paused = new WorkflowDefinition(new WorkflowKey("D", 2),
            List.of(new StepSpec.Wait("X", "approved", Duration.ofMinutes(5))));
    private final JdbcTemplate sql = new JdbcTemplate(source);
    private final JdbcWorkflowStore store = new JdbcWorkflowStore(source, new WorkflowRegistry(List.of(plan, paused)));
    private final String key = UUID.randomUUID().toString();
    private final StartRequest request = new StartRequest(plan.key(), key, Map.of("test", "chapter-4"));

    @BeforeAll
    static void migrate() {
        ChronosSchema.migrate(source);
    }

    @Test
    void concurrentStartsAndConflicts() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CyclicBarrier(4);
            var jobs = new ArrayList<Future<UUID>>();
            for (int i = 0; i < 4; i++) jobs.add(pool.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return store.start(request);
            }));
            var id = jobs.getFirst().get(20, TimeUnit.SECONDS);
            for (var job : jobs) assertEquals(id, job.get(20, TimeUnit.SECONDS));
            assertEquals(1, store.history(id, -1, 10).size());
            assertEquals(1, sql.queryForObject("SELECT count(*) FROM chronos.workflow_task WHERE run_id=?", Integer.class, id));
        }
        assertThrows(IllegalArgumentException.class, () -> store.start(new StartRequest(plan.key(), key, Map.of())));
        assertThrows(IllegalArgumentException.class, () -> store.start(new StartRequest(paused.key(), key, request.input())));
    }

    @Test
    void persistsProgressAndRejectsStaleReports() {
        var id = store.start(request);
        var claim = store.reserve(id).orElseThrow();
        store.finish(claim, new StepOutcome.Success("A", Map.of("result", "ok")));
        assertEquals(Optional.of("B"), store.find(id).orElseThrow().nextStep());
        assertEquals("ok", sql.queryForObject("SELECT output->>'result' FROM chronos.workflow_task WHERE run_id=? AND step_id='A'", String.class, id));
        assertThrows(IllegalStateException.class, () -> store.finish(claim, new StepOutcome.Success("A")));
        assertTrue(store.finish(store.reserve(id).orElseThrow(), new StepOutcome.Success("B")).isComplete());
        assertEquals(5, store.history(id, -1, 10).size());
    }

    @Test
    void rollsBackWhenCreatingBFails() {
        var id = store.start(request);
        var claim = store.reserve(id).orElseThrow();
        // Force the final insert to violate the logical task key for this test run only.
        sql.update("""
                INSERT INTO chronos.workflow_task(id,run_id,step_index,step_id,state)
                VALUES (?, ?, 1, 'B', 'CANCELLED')
                """, UUID.randomUUID(), id);
        try {
            assertThrows(DuplicateKeyException.class, () -> store.finish(claim, new StepOutcome.Success("A")));
            assertEquals(claim.revision(), store.find(id).orElseThrow().revision());
            assertEquals(2, store.history(id, -1, 10).size());
            assertEquals("LEASED", sql.queryForObject("SELECT state FROM chronos.workflow_task WHERE run_id=? AND step_id='A'", String.class, id));
        } finally {
            sql.update("DELETE FROM chronos.workflow_task WHERE run_id=? AND state='CANCELLED'", id);
        }
    }

    @Test
    void oversizedOutputStopsForReviewInsteadOfLeavingAnExpiredClaim() {
        var id = store.start(request);
        var claim = store.reserve(id).orElseThrow();
        var result = new StepOutcome.Success("A", Map.of("value", "x".repeat(65536)));
        assertEquals(WorkflowStatus.REVIEW, store.finish(claim, result).status());
        assertEquals("BLOCKED", sql.queryForObject("SELECT state FROM chronos.workflow_task WHERE run_id=?", String.class, id));
        assertTrue(store.reserve(id).isEmpty());
    }

    @Test
    void createsDurableWait() {
        var id = store.start(new StartRequest(paused.key(), key, Map.of()));
        assertEquals(WorkflowStatus.WAITING, store.find(id).orElseThrow().status());
        assertEquals("approved", sql.queryForObject("SELECT signal_key FROM chronos.workflow_wait WHERE run_id=?", String.class, id));
    }

    @Test
    void restartCheckpoint() {
        var checkpoint = new StartRequest(plan.key(), "chapter-4-reserved", Map.of());
        var id = store.start(checkpoint);
        if (store.find(id).orElseThrow().revision() == 0) {
            store.finish(store.reserve(id).orElseThrow(), new StepOutcome.Success("A"));
        }
        assertEquals(Optional.of("B"), store.find(id).orElseThrow().nextStep());
        System.out.println("Checkpoint " + id + " at B");
    }
}
