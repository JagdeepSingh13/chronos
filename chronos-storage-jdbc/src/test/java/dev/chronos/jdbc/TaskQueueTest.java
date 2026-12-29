package dev.chronos.jdbc;

import dev.chronos.api.StartRequest;
import dev.chronos.core.*;
import dev.chronos.engine.store.WorkflowStore.Invocation;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class TaskQueueTest {
    private static final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:55432/chronos", "chronos", System.getenv("CHRONOS_DB_PASSWORD"));
    private final JdbcTemplate sql = new JdbcTemplate(source);

    // Each test sees only its own queue, even on a database full of earlier runs.
    private final WorkflowKey key = new WorkflowKey("queue-" + UUID.randomUUID(), 1);
    private final WorkflowDefinition plan = new WorkflowDefinition(key, List.of(
            new StepSpec.Call("A", "read", new RetryPolicy(2, Duration.ofHours(1))),
            new StepSpec.Call("B", "write", RetryPolicy.ONCE)));
    private final WorkflowRegistry registry = new WorkflowRegistry(List.of(plan));
    private final JdbcWorkflowStore store = new JdbcWorkflowStore(source, registry);
    private final Set<WorkflowKey> supported = Set.of(key);
    private final StepOutcome.Success success = new StepOutcome.Success("A");

    @BeforeAll
    static void migrate() {
        ChronosSchema.migrate(source);
    }

    private UUID start() {
        return store.start(new StartRequest(key, UUID.randomUUID().toString(), Map.of()));
    }

    @Test
    void eightCallersGetOneLeaseAndOneClaimEvent() throws Exception {
        var id = start();
        var gate = new CyclicBarrier(8);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<Optional<Invocation>>>();
            for (int i = 0; i < gate.getParties(); i++) {
                jobs.add(pool.submit(() -> {
                    var worker = new JdbcWorkflowStore(source, registry);
                    gate.await(10, TimeUnit.SECONDS);
                    return worker.reserveNext(supported);
                }));
            }
            var winners = new ArrayList<Invocation>();
            for (var job : jobs) job.get(15, TimeUnit.SECONDS).ifPresent(winners::add);
            assertEquals(1, winners.size());
            var winner = winners.getFirst();
            assertEquals(id, winner.context().runId());
            assertEquals(1, winner.generation());
            assertEquals(1, winner.context().attempt());
            assertTrue(store.reserve(id).isEmpty());
            assertEquals(List.of("WORKFLOW_STARTED", "TASK_CLAIMED"),
                    store.history(id, -1, 10).stream().map(event -> event.kind()).toList());
        }
    }

    @Test
    void filtersExactNameAndVersionPairsBeforeLocking() {
        var another = new WorkflowKey(key.name() + "-other", 2);
        var wrongVersion = new WorkflowKey(key.name(), 2);
        var registry = new WorkflowRegistry(List.of(plan, new WorkflowDefinition(another, plan.steps()),
                new WorkflowDefinition(wrongVersion, plan.steps())));
        var worker = new JdbcWorkflowStore(source, registry);
        var skipped = worker.start(new StartRequest(wrongVersion, "oldest", Map.of()));
        var wanted = worker.start(new StartRequest(another, "next", Map.of()));
        assertTrue(worker.reserveNext(Set.of()).isEmpty());
        assertEquals(wanted, worker.reserveNext(Set.of(key, another)).orElseThrow().context().runId());
        assertEquals(0, worker.find(skipped).orElseThrow().revision());
    }

    @Test
    void skipsDelayedRetryAndIncrementsGenerationWhenDue() {
        var id = start();
        var first = store.reserveNext(supported).orElseThrow();
        store.finish(first, new StepOutcome.Failure("A", "busy", StepOutcome.Kind.TRANSIENT));
        assertTrue(store.reserveNext(supported).isEmpty());
        var other = start();
        assertEquals(other, store.reserveNext(supported).orElseThrow().context().runId());

        sql.update("UPDATE chronos.workflow_task SET available_at=now() WHERE run_id=?", id);
        var retry = store.reserveNext(supported).orElseThrow();
        assertEquals(first.context().operationId(), retry.context().operationId());
        assertEquals(2, retry.context().attempt());
        assertEquals(2, retry.generation());
        assertThrows(IllegalStateException.class, () -> store.finish(first, success));
        assertEquals(1, store.finish(retry, success).nextIndex());
    }

    @Test
    void wrongOwnerStaleGenerationAndExpiredLeaseCannotAdvanceOrScheduleB() {
        var id = start();
        var claim = store.reserveNext(supported).orElseThrow();
        var other = new JdbcWorkflowStore(source, registry);
        var stale = new Invocation(claim.handler(), claim.context(), claim.revision(), claim.generation() - 1);
        assertFalse(other.renew(claim));
        assertFalse(store.renew(stale));
        assertTrue(store.renew(claim));
        assertThrows(IllegalStateException.class, () -> other.finish(claim, success));
        assertThrows(IllegalStateException.class, () -> store.finish(stale, success));

        sql.update("UPDATE chronos.workflow_task SET lease_until=now() WHERE run_id=?", id);
        assertFalse(store.renew(claim));
        assertThrows(IllegalStateException.class, () -> store.finish(claim, success));
        var run = store.find(id).orElseThrow();
        assertEquals(0, run.nextIndex());
        assertEquals(claim.revision(), run.revision());
        assertEquals(2, store.history(id, -1, 10).size());
        assertEquals(List.of("LEASED"), sql.queryForList(
                "SELECT state FROM chronos.workflow_task WHERE run_id=?", String.class, id));
        assertTrue(store.reserveNext(supported).isEmpty());
        assertEquals(WorkflowStatus.REVIEW, store.find(id).orElseThrow().status());
        assertEquals("LEASE_REVIEW", store.history(id, -1, 10).getLast().kind());
        assertEquals(List.of("BLOCKED"), sql.queryForList(
                "SELECT state FROM chronos.workflow_task WHERE run_id=?", String.class, id));
    }

    @Test
    void cannotClaimInsideHostTransaction() {
        var id = start();
        var host = new TransactionTemplate(new JdbcTransactionManager(source));
        host.executeWithoutResult(tx -> {
            assertThrows(IllegalStateException.class, () -> store.reserveNext(supported));
            assertThrows(IllegalStateException.class, () -> store.reserve(id));
        });
        assertEquals(0, store.find(id).orElseThrow().revision());
    }
}
