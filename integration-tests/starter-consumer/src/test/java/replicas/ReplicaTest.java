package replicas;

import dev.chronos.api.ChronosClient;
import dev.chronos.core.WorkflowStatus;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import replicas.Replica.*;

import static dev.chronos.core.WorkflowStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** The submitting context never polls. Only child JVMs can advance these runs. */
class ReplicaTest {
    @TempDir Path gates;
    private final ApplicationContextRunner host = new ApplicationContextRunner()
            .withUserConfiguration(Host.class, Legacy.class, Safe.class, Unsafe.class)
            .withPropertyValues("spring.datasource.url=" + Replica.url(), "spring.datasource.username=postgres",
                    "spring.datasource.password=" + System.getenv("AUDIT_PASSWORD"), "chronos.worker.enabled=false");
    private JdbcTemplate db;
    private ChronosClient client;

    private void prepare(JdbcTemplate sql, ChronosClient commands) {
        db = sql;
        client = commands;
        db.execute("GRANT USAGE ON SCHEMA chronos TO replica_a");
        db.execute("GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA chronos TO replica_a");
    }

    @Test
    void processDeathReplaysOnlySafeWorkAndShutdownDrainsActiveAttempts() {
        host.run(app -> {
            prepare(app.getBean(JdbcTemplate.class), app.getBean(ChronosClient.class));
            try (var a = new Node("a")) {
                var safe = submit("hold-crash");
                var unsafe = client.startFresh(Unsafe.class, "hold-unsafe");
                var operation = started("hold-crash", 1, "a");
                started("hold-unsafe", 1, "a");
                try (var b = new Node("b")) {
                    var parallel = submit("parallel");
                    completed(parallel);
                    started("parallel", 1, "b");
                    assertRenewed(safe);
                    assertThat(connections("a")).isOne();
                    assertThat(connections("b")).isOne();
                    a.kill();
                    recovered(safe, "hold-crash", operation);
                    status(unsafe, REVIEW);
                    assertThat(client.history(unsafe, -1, 20)).extracting(ChronosClient.RunEvent::kind)
                            .containsExactly("WORKFLOW_STARTED", "TASK_CLAIMED", "LEASE_REVIEW");
                    assertThat(gates.resolve("hold-unsafe.2")).doesNotExist();

                    var first = submit("hold-drain1");
                    var second = submit("hold-drain2");
                    started("hold-drain1", 1, "b");
                    started("hold-drain2", 1, "b");
                    var queued = submit("queued");
                    b.stop();
                    assertRenewed(first);
                    release("hold-drain1");
                    release("hold-drain2");
                    b.awaitExit();
                    completed(first);
                    completed(second);
                    assertThat(client.inspect(queued).orElseThrow().revision()).isZero();
                    try (var replacement = new Node("a")) {
                        completed(queued);
                        started("queued", 1, "a");
                    }
                }
            }
        });
    }

    @Test
    void lostConnectivityFencesTheOldOwnerAndDeploymentKeepsVersionsPinned() {
        host.run(app -> {
            prepare(app.getBean(JdbcTemplate.class), app.getBean(ChronosClient.class));
            UUID id;
            try (var a = new Node("a")) {
                id = submit("hold-network");
                var operation = started("hold-network", 1, "a");
                try (var b = new Node("b")) {
                    assertRenewed(id);
                    // Disable reconnects and sever only A's real PostgreSQL sessions.
                    db.execute("ALTER ROLE replica_a NOLOGIN");
                    UUID old;
                    try {
                        db.execute("""
                                SELECT pg_terminate_backend(pid) FROM pg_stat_activity
                                WHERE datname=current_database() AND usename='replica_a'
                                """);
                        await().until(() -> connections("a") == 0);
                        recovered(id, "hold-network", operation);
                        old = client.startFresh(Legacy.class, "old");
                        var newer = submit("new");
                        completed(newer);
                        started("new", 1, "b");
                        assertThat(client.inspect(old).orElseThrow().revision()).isZero();
                    } finally {
                        db.execute("ALTER ROLE replica_a LOGIN");
                    }
                    // A reconnects, sees the superseded claim and discards the late response.
                    a.awaitLog("Lease lost for task " + operation);
                    release("hold-network");
                    completed(old);
                    assertThat(client.output(old, "send", String.class)).contains("a");
                }
                // Closing A waits for its handler, so the final assertions include the late result.
            }
            assertThat(client.history(id, -1, 20)).hasSize(5);
            assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(COMPLETED);
        });
    }

    @Test
    void bothReplicasShareTheQueueWithoutDuplicateClaims() {
        host.run(app -> {
            prepare(app.getBean(JdbcTemplate.class), app.getBean(ChronosClient.class));
            try (var a = new Node("a"); var b = new Node("b")) {
                var runs = IntStream.range(0, 4).mapToObj(i -> submit("hold-batch" + i)).toList();
                // Four blocked calls must fill two slots in each JVM. Each pool has just one connection.
                await().untilAsserted(() -> assertThat(db.queryForList("""
                        SELECT count(*) FROM chronos.workflow_task WHERE state='LEASED' GROUP BY owner
                        """, Integer.class)).containsExactly(2, 2));
                assertThat(connections("a")).isOne();
                assertThat(connections("b")).isOne();
                var next = submit("fifth");
                assertThat(client.inspect(next).orElseThrow().revision()).isZero();
                for (int i = 0; i < runs.size(); i++) release("hold-batch" + i);
                for (var id : runs) {
                    completed(id);
                    assertThat(client.history(id, -1, 20)).extracting(ChronosClient.RunEvent::kind)
                            .containsExactly("WORKFLOW_STARTED", "TASK_CLAIMED", "STEP_SUCCEEDED");
                }
                completed(next);
            }
        });
    }

    @Test
    void aClaimThatExpiredDuringCommitCannotStartTheHandler() {
        host.run(app -> {
            prepare(app.getBean(JdbcTemplate.class), app.getBean(ChronosClient.class));
            // Stall the initial lease write longer than its three-second lifetime in this disposable DB.
            db.execute("""
                    CREATE FUNCTION slow_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM pg_sleep(4);
                        RETURN NEW;
                    END $$
                    """);
            db.execute("""
                    CREATE TRIGGER slow_claim AFTER UPDATE ON chronos.workflow_task
                    FOR EACH ROW WHEN (NEW.state='LEASED' AND OLD.state='READY' AND NEW.attempt=1)
                    EXECUTE FUNCTION slow_claim()
                    """);
            try (var a = new Node("a")) {
                var id = submit("slow-commit");
                completed(id);
                assertThat(gates.resolve("slow-commit.1")).doesNotExist();
                var operation = started("slow-commit", 2, "a");
                assertThat(client.output(id, "send", String.class)).contains(operation.toString());
            } finally {
                db.execute("DROP TRIGGER slow_claim ON chronos.workflow_task");
                db.execute("DROP FUNCTION slow_claim()");
            }
        });
    }

    private UUID submit(String key) {
        return client.start(Safe.class, key, key);
    }

    private void status(UUID id, WorkflowStatus expected) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(expected));
    }

    private void completed(UUID id) { status(id, COMPLETED); }

    private void recovered(UUID id, String key, UUID operation) throws IOException {
        completed(id);
        assertThat(started(key, 2, "b")).isEqualTo(operation);
        assertThat(gates.resolve(key + ".accepted-a")).exists();
        assertThat(gates.resolve(key + ".accepted-b")).doesNotExist();
        assertThat(client.output(id, "send", String.class)).contains(operation.toString());
        assertThat(client.history(id, -1, 20)).extracting(ChronosClient.RunEvent::kind)
                .containsExactly("WORKFLOW_STARTED", "TASK_CLAIMED", "LEASE_RETRY_SCHEDULED",
                        "TASK_CLAIMED", "STEP_SUCCEEDED");
    }

    private UUID started(String input, int attempt, String node) throws IOException {
        var marker = gates.resolve(input + "." + attempt);
        var prefix = node + ":";
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(marker).exists();
            assertThat(Files.readString(marker)).startsWith(prefix).hasSize(prefix.length() + 36);
        });
        return UUID.fromString(Files.readString(marker).substring(prefix.length()));
    }

    private void release(String key) throws IOException {
        Files.createFile(gates.resolve(key + ".release"));
    }

    private int connections(String node) {
        return db.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE application_name=?",
                Integer.class, "chronos-" + node);
    }

    private void assertRenewed(UUID id) {
        String sql = "SELECT lease_until FROM chronos.workflow_task WHERE run_id=? AND state='LEASED'";
        var initial = db.queryForObject(sql, java.sql.Timestamp.class, id);
        await().atMost(Duration.ofSeconds(5)).until(() -> db.queryForObject(sql, java.sql.Timestamp.class, id).after(initial));
        assertThat(client.inspect(id).orElseThrow().revision()).isOne();
    }

    private final class Node implements AutoCloseable {
        private final Process process;
        private final Path log;

        Node(String name) throws Exception {
            var ready = gates.resolve(name + ".ready");
            Files.deleteIfExists(ready);
            log = Files.createTempFile(gates, name, ".log");
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    Replica.class.getName(), name, gates.toString());
            builder.environment().put("SPRING_DATASOURCE_PASSWORD", System.getenv("AUDIT_PASSWORD"));
            process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                await().atMost(Duration.ofSeconds(30)).until(() -> Files.exists(ready) || !process.isAlive());
                assertThat(process.isAlive()).withFailMessage(() -> "Worker startup failed: " + logs()).isTrue();
            } catch (Throwable error) {
                kill();
                throw error;
            }
        }

        private String logs() {
            try { return Files.readString(log); }
            catch (IOException ex) { throw new IllegalStateException(ex); }
        }

        void awaitLog(String message) {
            await().atMost(Duration.ofSeconds(15)).until(() -> logs().contains(message));
        }

        void stop() throws IOException { process.getOutputStream().close(); }

        void awaitExit() throws InterruptedException {
            assertThat(process.waitFor(25, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        }

        void kill() throws InterruptedException {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }

        public void close() throws Exception {
            if (!process.isAlive()) return;
            try {
                stop();
                awaitExit();
            } finally {
                if (process.isAlive()) kill();
            }
        }
    }
}
