package dev.chronos.jdbc;

import dev.chronos.api.*;
import dev.chronos.core.*;
import dev.chronos.core.StepSpec.*;
import dev.chronos.core.StepOutcome.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static dev.chronos.core.WorkflowStatus.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class LongRunningTest {
    private static final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:55432/chronos", "chronos", System.getenv("CHRONOS_DB_PASSWORD"));
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final WorkflowKey key = new WorkflowKey("long-" + UUID.randomUUID(), 1);
    private final RetryPolicy safe = new RetryPolicy(2, Duration.ZERO, Duration.ZERO, true);
    private final Call a = new Call("A", "A", safe, new Call("undoA", "undoA", safe));
    private final Call b = new Call("B", "B", safe, new Call("undoB", "undoB", safe));
    private final Wait gate = new Wait("approval", "approved", Duration.ofHours(1));
    private final WorkflowDefinition plan = new WorkflowDefinition(key, List.of(a, b, gate));
    private JdbcWorkflowStore store = open(plan);

    private void resolve(UUID id, ReviewDecision decision) {
        var target = store.reviewTarget(id).orElseThrow(IllegalStateException::new);
        store.resolve(id, decision, target.task());
    }

    @BeforeAll
    static void migrate() { ChronosSchema.migrate(source); }

    private JdbcWorkflowStore open(WorkflowDefinition definition) {
        return new JdbcWorkflowStore(source, new WorkflowRegistry(List.of(definition)));
    }

    private UUID start() {
        return store.start(new StartRequest(key, UUID.randomUUID().toString(), Map.of()));
    }

    private WorkflowRun succeed(UUID id, String step) {
        var task = store.reserve(id).orElseThrow();
        assertEquals(step, task.context().stepId());
        return store.finish(task, new Success(step, Map.of("result", step)));
    }

    @Test
    void earlySignalSurvivesRestartAndDeliveryIdsAreImmutable() {
        store = open(new WorkflowDefinition(key, List.of(a, gate, b)));
        var id = start();
        var first = store.reserve(id).orElseThrow();
        store.signal(id, "approved", "1", Map.of("by", "Alice"));
        assertEquals(ACTIVE, store.finish(first, new Success("A")).status());
        store = open(new WorkflowDefinition(key, List.of(a, gate, b)));
        store.signal(id, "approved", "1", Map.of("by", "Alice"));
        assertThrows(IllegalArgumentException.class, () -> store.signal(id, "approved", "1", Map.of()));
        var second = store.reserve(id).orElseThrow();
        assertEquals("Alice", second.context().outputs().get("approval").get("by"));
        assertTrue(store.finish(second, new Success("B")).isComplete());
        assertTrue(store.reserve(id).isEmpty());
    }

    @Test
    void dueDeadlineAndConcurrentSignalProduceOnlyOneContinuation() throws Exception {
        store = open(new WorkflowDefinition(key, List.of(new Wait("X", "ok", Duration.ofDays(1), false), a)));
        var id = start();
        db.update("UPDATE chronos.workflow_wait SET due_at=now() WHERE run_id=?", id);
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var poll = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return store.reserveNext(Set.of(key)); });
            var push = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); store.signal(id, "ok", "one", Map.of()); return id; });
            push.get(10, TimeUnit.SECONDS);
            var task = poll.get(10, TimeUnit.SECONDS).or(() -> store.reserve(id)).orElseThrow();
            assertTrue(task.context().outputs().isEmpty());
            assertTrue(store.finish(task, new Success("A")).isComplete());
        }
        assertEquals(List.of("WORKFLOW_STARTED", "WAIT_TIMED_OUT", "TASK_CLAIMED", "STEP_SUCCEEDED"),
                store.history(id, -1, 10).stream().map(ChronosClient.RunEvent::kind).toList());
    }

    @Test
    void timerCanBeLastAndTimeoutCanRequireCleanup() {
        store = open(new WorkflowDefinition(key, List.of(Wait.timer("sleep", Duration.ofHours(1)))));
        var id = start();
        assertTrue(store.reserveNext(Set.of(key)).isEmpty());
        db.update("UPDATE chronos.workflow_wait SET due_at=now() WHERE run_id=?", id);
        assertTrue(store.reserveNext(Set.of(key)).isEmpty());
        assertTrue(store.find(id).orElseThrow().isComplete());
        store = open(plan);
        id = start();
        succeed(id, "A");
        succeed(id, "B");
        db.update("UPDATE chronos.workflow_wait SET due_at=now() WHERE run_id=?", id);
        succeed(id, "undoB");
        assertEquals(FAILED, succeed(id, "undoA").status());
    }

    @Test
    void cancelWhileLeasedThenCrashDuringReverseCleanup() {
        var id = start();
        succeed(id, "A");
        var task = store.reserve(id).orElseThrow();
        store.cancel(id, "cancel");
        assertEquals(CANCELLING, store.find(id).orElseThrow().status());
        assertEquals(COMPENSATING, store.finish(task, new Success("B", Map.of("ref", "42"))).status());
        var undo = store.reserve(id).orElseThrow();
        assertEquals("42", undo.context().outputs().get("B").get("ref"));
        assertNotEquals(task.context().operationId(), undo.context().operationId());
        db.update("UPDATE chronos.workflow_task SET lease_until=now() WHERE id=?", undo.context().operationId());
        store = open(plan);
        var replacement = store.reserveNext(Set.of(key)).orElseThrow();
        assertEquals(undo.context().operationId(), replacement.context().operationId());
        assertThrows(IllegalStateException.class, () -> store.finish(undo, new Success("undoB")));
        store.finish(replacement, new Success("undoB"));
        assertEquals(CANCELLED, succeed(id, "undoA").status());
        store.cancel(id, "cancel");
        assertTrue(store.reserve(id).isEmpty());
    }

    @Test
    void uncertainCancellationAndFailedCleanupNeedSeparateAuditedDecisions() {
        var id = start();
        var claim = store.reserve(id).orElseThrow();
        store.cancel(id, "cancel");
        db.update("UPDATE chronos.workflow_task SET lease_until=now() WHERE id=?", claim.context().operationId());
        assertTrue(store.reserve(id).isEmpty());
        var review = store.find(id).orElseThrow();
        assertEquals(REVIEW, review.status());
        var decision = new ReviewDecision(review.revision(), "ops", "ledger 123",
                ReviewDecision.Result.CONFIRMED_SUCCESS, Map.of("receipt", "123"));
        resolve(id, decision);
        assertThrows(IllegalStateException.class, () -> resolve(id, decision));
        var undo = store.reserve(id).orElseThrow();
        var blocked = store.finish(undo, new Failure("undoA", "unavailable"));
        assertEquals(REVIEW, blocked.status());
        var target = store.reviewTarget(id).orElseThrow().task();
        assertEquals("undoA", target.stepId());
        assertEquals(WorkflowOperator.Direction.COMPENSATE, target.direction());
        assertEquals(undo.context().operationId(), target.operationId());
        assertThrows(IllegalArgumentException.class, () -> resolve(id, new ReviewDecision(blocked.revision(),
                "ops", "not reversed", ReviewDecision.Result.CONFIRMED_NO_EFFECT, Map.of())));
        resolve(id, new ReviewDecision(blocked.revision(), "ops", "manual refund",
                ReviewDecision.Result.CONFIRMED_SUCCESS, Map.of()));
        assertEquals(CANCELLED, store.find(id).orElseThrow().status());
        assertEquals("manual refund", store.history(id, -1, 20).getLast().detail().get("evidence"));
    }

    @Test
    void cancelBeforeFirstClaimAndDuringRetryBackoff() {
        var untouched = start();
        store.cancel(untouched, "stop");
        assertEquals(CANCELLED, store.find(untouched).orElseThrow().status());
        assertTrue(store.reserve(untouched).isEmpty());

        var delayed = new RetryPolicy(2, Duration.ofHours(1), Duration.ofHours(1), true);
        store = open(new WorkflowDefinition(key, List.of(new Call("A", "A", delayed))));
        var id = start();
        store.reserve(id).orElseThrow();
        db.update("UPDATE chronos.workflow_task SET lease_until=now() WHERE run_id=?", id);
        assertTrue(store.reserve(id).isEmpty());
        store.cancel(id, "stop");
        var run = store.find(id).orElseThrow();
        assertEquals(REVIEW, run.status());
        resolve(id, new ReviewDecision(run.revision(), "operator", "No record at provider",
                ReviewDecision.Result.CONFIRMED_NO_EFFECT, Map.of()));
        assertEquals(CANCELLED, store.find(id).orElseThrow().status());
    }

    @Test
    void failedForwardStepOnlyReversesEarlierSuccesses() {
        var id = start();
        succeed(id, "A");
        var failed = store.finish(store.reserve(id).orElseThrow(), new Failure("B", "declined"));
        assertEquals(COMPENSATING, failed.status());
        var first = store.reserve(id).orElseThrow();
        store.finish(first, new Failure("undoA", "busy", Kind.TRANSIENT));
        var done = succeed(id, "undoA");
        assertEquals(FAILED, done.status());
        assertEquals("declined", done.failureReason().orElseThrow());
    }

    @Test
    void lostReplySurvivesRestartAndARefusedRetryCannotTriggerCleanup() {
        var id = start();
        succeed(id, "A");
        var original = store.reserve(id).orElseThrow();
        store.finish(original, new Failure("B", "reply lost", Kind.RETRYABLE_UNKNOWN));
        store = open(plan);
        var retry = store.reserve(id).orElseThrow();
        assertEquals(original.context().operationId(), retry.context().operationId());
        assertEquals(REVIEW, store.finish(retry, new Failure("B", "refused", Kind.TRANSIENT)).status());
        assertTrue(store.reserve(id).isEmpty());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM chronos.workflow_task WHERE run_id=? AND direction='COMPENSATE'",
                Integer.class, id));
    }

    @Test
    void reviewOfFailedCorrectionPreservesTheOriginalFailure() {
        var id = start();
        succeed(id, "A");
        store.finish(store.reserve(id).orElseThrow(), new Failure("B", "declined"));
        store.finish(store.reserve(id).orElseThrow(), new Failure("undoA", "refund unavailable"));
        var task = store.reviewTarget(id).orElseThrow().task();
        assertEquals("declined", task.originalFailure().orElseThrow());
        resolve(id, new ReviewDecision(task.revision(), "ops", "manual refund",
                ReviewDecision.Result.CONFIRMED_SUCCESS, Map.of()));
        assertEquals("declined", store.find(id).orElseThrow().failureReason().orElseThrow());
    }

    @Test
    void changedPlanCannotStealWorkEvenWithSameNameAndVersion() {
        var id = start();
        var wrong = open(new WorkflowDefinition(key, List.of(b, a, gate)));
        assertTrue(wrong.reserveNext(Set.of(key)).isEmpty());
        assertThrows(IllegalStateException.class, () -> wrong.reserve(id));
        assertEquals("A", store.reserveNext(Set.of(key)).orElseThrow().context().stepId());
    }
}
