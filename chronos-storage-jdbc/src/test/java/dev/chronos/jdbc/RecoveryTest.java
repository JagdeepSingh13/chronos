package dev.chronos.jdbc;

import dev.chronos.api.ActivityContext;
import dev.chronos.api.StartRequest;
import dev.chronos.core.*;
import dev.chronos.engine.store.WorkflowStore.Invocation;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class RecoveryTest {
    private static final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:55432/chronos", "chronos", System.getenv("CHRONOS_DB_PASSWORD"));
    private final JdbcTemplate sql = new JdbcTemplate(source);
    private final WorkflowKey key = new WorkflowKey("crash-" + UUID.randomUUID(), 1);
    private final RetryPolicy safe = new RetryPolicy(2, Duration.ZERO, Duration.ZERO, true);

    @BeforeAll
    static void migrate() {
        ChronosSchema.migrate(source);
    }

    private static JdbcWorkflowStore store(WorkflowKey key, RetryPolicy policy) {
        var plan = new WorkflowDefinition(key, List.of(
                new StepSpec.Call("A", "quote", RetryPolicy.ONCE),
                new StepSpec.Call("B", "issue", policy),
                new StepSpec.Call("C", "notify", RetryPolicy.ONCE)));
        return new JdbcWorkflowStore(source, new WorkflowRegistry(List.of(plan)));
    }

    private UUID readyAtB(JdbcWorkflowStore store) {
        var id = store.start(new StartRequest(key, "order", Map.of()));
        store.finish(store.reserve(id).orElseThrow(), new StepOutcome.Success("A", Map.of("cents", "750")));
        return id;
    }

    private void expire(UUID id) {
        assertEquals(1, sql.update("""
                UPDATE chronos.workflow_task SET lease_until=now() WHERE run_id=? AND state='LEASED'
                """, id));
    }

    // Only the child JVM runs main. It pauses after the receiver commits and before finish.
    public static void main(String[] args) throws Exception {
        var test = new RecoveryTest();
        var worker = store(new WorkflowKey(args[0], 1), test.safe);
        var task = worker.reserve(UUID.fromString(args[1])).orElseThrow();
        issue(task.context(), "public.test_effect_" + task.context().runId().toString().replace("-", ""));
        System.in.read();
    }

    private static Map<String, String> issue(ActivityContext ctx, String table) {
        return new JdbcIdempotency(source).once(ctx.operationId(), "issue", ctx.outputs().get("A"), db -> {
            String receipt = UUID.randomUUID().toString();
            db.update("INSERT INTO " + table + " (receipt) VALUES (?)", receipt);
            return Map.of("receipt", receipt);
        });
    }

    @Test
    void crash() throws Exception {
        var original = store(key, safe);
        var id = readyAtB(original);
        String table = "public.test_effect_" + id.toString().replace("-", "");
        // No unique constraint here. A duplicated effect would produce two rows.
        sql.execute("CREATE TABLE " + table + " (receipt text NOT NULL)");
        try {
            System.out.println("Run " + id + "   A committed. Child JVM claims B.");
            var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    RecoveryTest.class.getName(), key.name(), id.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
            try {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (sql.queryForObject("SELECT count(*) FROM " + table, Integer.class) == 0) {
                    assertTrue(child.isAlive() && System.nanoTime() < end, "Child failed to commit B");
                    Thread.sleep(40);
                }
                assertTrue(child.isAlive());
            } finally {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
            assertTrue(original.output(id, "B").isEmpty());
            var operation = sql.queryForObject("""
                    SELECT id FROM chronos.workflow_task WHERE run_id=? AND step_id='B'
                    """, UUID.class, id);
            assertTrue(original.reserve(id).isEmpty());
            System.out.println("1   Receiver committed. Child stopped before saving B. Lease still active.");
            expire(id);
            var replacement = store(key, safe);
            var retry = replacement.reserveNext(Set.of(key)).orElseThrow();
            assertEquals(operation, retry.context().operationId());
            assertEquals(2, retry.generation());
            assertEquals(2, retry.context().attempt());
            var output = issue(retry.context(), table);
            assertEquals(List.of(output.get("receipt")), sql.queryForList("SELECT receipt FROM " + table, String.class));
            replacement.finish(retry, new StepOutcome.Success("B", output));
            System.out.println("2   Lease expired in test. B attempt 2, same operation ID, one stored receipt.");
            var last = replacement.reserve(id).orElseThrow();
            assertEquals(output, last.context().outputs().get("B"));
            assertTrue(replacement.finish(last, new StepOutcome.Success("C")).isComplete());
            assertEquals(1, replacement.history(id, -1, 20).stream()
                    .filter(e -> e.kind().equals("LEASE_RETRY_SCHEDULED")).count());
            System.out.println("3   C received the original receipt. COMPLETED.");
        } finally {
            sql.execute("DROP TABLE " + table);
        }
    }

    @Test
    void competingRecoveriesFenceOldOwnerAndExhaustionRequiresReview() throws Exception {
        var first = store(key, safe);
        var id = readyAtB(first);
        var old = first.reserve(id).orElseThrow();
        expire(id);
        var barrier = new CyclicBarrier(4);
        var winners = new ArrayList<Invocation>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<Optional<Invocation>>>();
            for (int i = 0; i < 4; i++) jobs.add(pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return store(key, safe).reserveNext(Set.of(key));
            }));
            for (var job : jobs) job.get(10, TimeUnit.SECONDS).ifPresent(winners::add);
        }
        assertEquals(1, winners.size());
        assertEquals(old.context().operationId(), winners.getFirst().context().operationId());
        assertFalse(first.renew(old));
        assertThrows(IllegalStateException.class, () -> first.finish(old, new StepOutcome.Success("B")));
        expire(id);
        assertTrue(first.reserve(id).isEmpty());
        assertEquals(WorkflowStatus.REVIEW, first.find(id).orElseThrow().status());
        assertTrue(first.reserveNext(Set.of(key)).isEmpty());
        assertEquals("LEASE_REVIEW", first.history(id, -1, 20).getLast().kind());
    }

    @Test
    void restartDuringBackoffKeepsDeadlineAndAttemptBudget() {
        var delay = Duration.ofHours(1);
        var policy = new RetryPolicy(2, delay, delay, true);
        var first = store(key, policy);
        var id = readyAtB(first);
        var old = first.reserve(id).orElseThrow();
        expire(id);
        assertTrue(first.reserve(id).isEmpty());
        var next = store(key, policy);
        assertTrue(next.reserveNext(Set.of(key)).isEmpty());
        assertTrue(sql.queryForObject("""
                SELECT state='READY' AND attempt=1 AND available_at > now() + interval '59 minutes'
                FROM chronos.workflow_task WHERE run_id=? AND step_id='B'
                """, Boolean.class, id));
        sql.update("UPDATE chronos.workflow_task SET available_at=now() WHERE run_id=? AND step_id='B'", id);
        var retry = next.reserve(id).orElseThrow();
        assertEquals(old.context().operationId(), retry.context().operationId());
        assertEquals(2, retry.context().attempt());
        var busy = new StepOutcome.Failure("B", "busy", StepOutcome.Kind.TRANSIENT);
        // The refusal only describes attempt two. Attempt one lost its lease.
        assertEquals(WorkflowStatus.REVIEW, next.finish(retry, busy).status());
    }

    @Test
    void receiverRollsBackAndSerializesDuplicateDeliveries() throws Exception {
        var receiver = new JdbcIdempotency(source);
        var op = UUID.randomUUID();
        var input = Map.of("amount", "750");
        assertThrows(IllegalStateException.class, () -> receiver.once(op, "issue", input, db -> {
            throw new IllegalStateException("rollback");
        }));
        var effects = new AtomicInteger();
        var gate = new CyclicBarrier(4);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<Map<String, String>>>();
            for (int i = 0; i < 4; i++) jobs.add(pool.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                return receiver.once(op, "issue", input, db -> Map.of("n", "" + effects.incrementAndGet()));
            }));
            for (var job : jobs) assertEquals(Map.of("n", "1"), job.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, effects.get());
        assertThrows(IllegalArgumentException.class, () -> receiver.once(op, "issue", Map.of(), db -> Map.of()));
        assertThrows(IllegalArgumentException.class, () -> receiver.once(op, "other", input, db -> Map.of()));
    }
}
