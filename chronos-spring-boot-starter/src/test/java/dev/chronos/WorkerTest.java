package dev.chronos;

import dev.chronos.api.*;
import dev.chronos.boot.worker.ChronosWorker;
import dev.chronos.core.*;
import dev.chronos.jdbc.ChronosSchema;
import dev.chronos.engine.TaskWorker;
import dev.chronos.engine.DefaultChronosClient;
import dev.chronos.engine.store.WorkflowStore;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class WorkerTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {}

    // Each test polls only its own workflow version.
    private static final String URL = "jdbc:postgresql://127.0.0.1:55432/chronos";
    private final WorkflowKey key = new WorkflowKey("worker-" + UUID.randomUUID(), 1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final BlockingQueue<UUID> started = new LinkedBlockingQueue<>();
    private final CountDownLatch interrupted = new CountDownLatch(1);

    private final Activity handler = new Activity() {
        public String name() { return "work"; }

        public StepOutcome execute(ActivityContext ctx) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            started.add(ctx.runId());
            try {
                if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Test timeout");
            } catch (InterruptedException ex) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            if (ctx.input().containsKey("retry") && ctx.attempt() == 1) {
                return new StepOutcome.Failure("A", "busy", StepOutcome.Kind.TRANSIENT);
            }
            return new StepOutcome.Success("A");
        }
    };

    private ApplicationContextRunner host() {
        return host(new RetryPolicy(2, Duration.ofMillis(100)));
    }

    private ApplicationContextRunner host(RetryPolicy policy) {
        var call = new StepSpec.Call("A", "work", policy);
        return new ApplicationContextRunner().withUserConfiguration(Host.class)
                .withBean(WorkflowDefinition.class, () -> new WorkflowDefinition(key, List.of(call)))
                .withBean(Activity.class, () -> handler)
                .withPropertyValues("spring.datasource.url=" + URL,
                        "spring.datasource.username=chronos",
                        "spring.datasource.password=" + System.getenv("CHRONOS_DB_PASSWORD"),
                        "spring.datasource.hikari.connection-timeout=2000",
                        "chronos.worker.enabled=true", "chronos.worker.concurrency=2",
                        "chronos.worker.poll-interval=30ms", "chronos.worker.lease-duration=3s");
    }

    @Test
    void worker() {
        // Flyway needs an additional connection during setup. Isolate the worker's pool.
        ChronosSchema.migrate(new DriverManagerDataSource(URL, "chronos", System.getenv("CHRONOS_DB_PASSWORD")));
        var singleConnection = host().withPropertyValues("chronos.schema.initialize=false",
                "spring.datasource.hikari.maximum-pool-size=1");
        singleConnection.run(app -> {
            var client = app.getBean(ChronosClient.class);
            var worker = app.getBean(ChronosWorker.class);
            var sql = new JdbcTemplate(app.getBean(DataSource.class));
            var first = client.start(new StartRequest(key, "first", Map.of()));
            var second = client.start(new StartRequest(key, "second", Map.of()));
            trace("Run three requests with two worker slots and one database connection");
            try {
                assertThat(List.of(started.poll(5, TimeUnit.SECONDS), started.poll(5, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(first, second);
                var third = client.start(new StartRequest(key, "third", Map.of("retry", "yes")));
                var deadline = leaseUntil(sql, first);
                await().atMost(Duration.ofSeconds(4)).until(() -> leaseUntil(sql, first).isAfter(deadline));
                assertThat(client.inspect(first).orElseThrow().revision()).isOne();
                assertThat(client.inspect(second).orElseThrow().revision()).isOne();
                assertThat(client.inspect(third).orElseThrow().revision()).isZero();
                trace("1   Two handlers busy. Third run still READY. Lease extended without a new event.");

                var stopping = Thread.startVirtualThread(worker::stop);
                await().atMost(Duration.ofSeconds(2)).until(() -> !worker.isRunning());
                release.countDown();
                assertThat(stopping.join(Duration.ofSeconds(6))).isTrue();
                for (var id : List.of(first, second)) {
                    assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
                }
                assertThat(client.inspect(third).orElseThrow().revision()).isZero();
                trace("2   Shutdown drained both handlers. Third run still READY.");

                worker.start();
                await().atMost(Duration.ofSeconds(5)).until(() ->
                        client.inspect(third).orElseThrow().status() == WorkflowStatus.COMPLETED);
                assertThat(client.history(third, -1, 10)).extracting(ChronosClient.RunEvent::kind)
                        .containsExactly("WORKFLOW_STARTED", "TASK_CLAIMED", "RETRY_SCHEDULED",
                                "TASK_CLAIMED", "STEP_SUCCEEDED");
                trace("3   Restart picked up run three. Busy once, retried, COMPLETED. No manual ticks.");
            } finally {
                release.countDown();
            }
        });
    }

    private Instant leaseUntil(JdbcTemplate sql, UUID id) {
        return sql.queryForObject("SELECT lease_until FROM chronos.workflow_task WHERE run_id=?",
                (rs, n) -> rs.getTimestamp(1).toInstant(), id);
    }

    @Test
    void pollingRecoversAfterRealLeaseExpiryWithoutManualTicks() {
        var delay = Duration.ofMillis(100);
        host(new RetryPolicy(2, delay, delay, true))
                .withPropertyValues("chronos.worker.lease-duration=1s")
                .run(app -> {
                    var worker = app.getBean(ChronosWorker.class);
                    worker.stop();
                    var client = app.getBean(ChronosClient.class);
                    var store = app.getBean(WorkflowStore.class);
                    var id = client.start(new StartRequest(key, "lost", Map.of()));
                    var lost = store.reserve(id).orElseThrow();
                    release.countDown();
                    worker.start();
                    await().atMost(Duration.ofSeconds(6)).until(() ->
                            client.inspect(id).orElseThrow().status() == WorkflowStatus.COMPLETED);
                    assertThat(started).containsExactly(id);
                    assertThat(store.renew(lost)).isFalse();
                    assertThat(client.history(id, -1, 10)).extracting(ChronosClient.RunEvent::kind)
                            .containsExactly("WORKFLOW_STARTED", "TASK_CLAIMED", "LEASE_RETRY_SCHEDULED",
                                    "TASK_CLAIMED", "STEP_SUCCEEDED");
                });
    }

    @Test
    void interruptsBlockedHandlerAtDeadline() {
        host().withPropertyValues("chronos.worker.enabled=false").run(app -> {
            var client = app.getBean(DefaultChronosClient.class);
            var id = client.start(new StartRequest(key, "blocked", Map.of()));
            var worker = new TaskWorker(client, 1, Duration.ofMillis(30), Duration.ofSeconds(1));
            try {
                assertThat(started.poll(5, TimeUnit.SECONDS)).isEqualTo(id);
            } finally {
                worker.shutdown(Duration.ofMillis(100));
            }
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(client.inspect(id).orElseThrow().revision()).isOne();
        });
    }

    private void trace(String line) {
        if ("worker".equals(System.getProperty("chronos.trace"))) System.out.println(line);
    }
}
