package dev.chronos;

import dev.chronos.api.*;
import dev.chronos.core.*;
import dev.chronos.engine.store.WorkflowStore;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class EngineTest {
    // A unique plan name keeps queue ticks away from other tests and previous recordings.
    private final WorkflowKey key = new WorkflowKey("engine-" + UUID.randomUUID(), 1);

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {
        @Bean
        WorkflowDefinition plan(WorkflowKey key) {
            return new WorkflowDefinition(key, List.of(
                    new StepSpec.Call("A", "read", new RetryPolicy(2, Duration.ZERO)),
                    new StepSpec.Call("B", "write", RetryPolicy.ONCE)));
        }

        @Bean
        Activity read() {
            var previous = new AtomicReference<UUID>();
            return activity("read", ctx -> {
                String value = ctx.input().get("value");
                if ("throw".equals(value)) throw new IllegalStateException("private data");
                if ("reject".equals(value)) return new StepOutcome.Failure("A", "invalid");
                if ("retry".equals(value)) {
                    if (ctx.attempt() == 1) {
                        previous.set(ctx.operationId());
                        return new StepOutcome.Failure("A", "busy", StepOutcome.Kind.TRANSIENT);
                    }
                    assertThat(ctx.operationId()).isEqualTo(previous.get());
                }
                return new StepOutcome.Success(ctx.stepId(), Map.of("result", value.toUpperCase(Locale.ROOT)));
            });
        }

        @Bean
        Activity write() {
            return activity("write", ctx -> {
                assertThat(ctx.outputs().get("A")).containsEntry("result", ctx.input().get("value").toUpperCase(Locale.ROOT));
                return new StepOutcome.Success(ctx.stepId());
            });
        }

        private Activity activity(String name, Function<ActivityContext, StepOutcome> action) {
            return new Activity() {
                public String name() { return name; }
                public StepOutcome execute(ActivityContext context) {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    if (System.getProperty("chronos.trace") != null) {
                        System.out.printf("   execute %s (%s)  attempt=%d  previous outputs=%s%n",
                                context.stepId(), name, context.attempt(), context.outputs());
                    }
                    return action.apply(context);
                }
            };
        }
    }

    private StartRequest request(String value) {
        return new StartRequest(key, UUID.randomUUID().toString(), Map.of("value", value));
    }

    private ApplicationContextRunner host() {
        return new ApplicationContextRunner().withUserConfiguration(Host.class)
                .withBean(WorkflowKey.class, () -> key)
                .withPropertyValues("spring.datasource.url=jdbc:postgresql://127.0.0.1:55432/chronos",
                        "spring.datasource.username=chronos",
                        "spring.datasource.hikari.connection-init-sql=SET lock_timeout = '3s'",
                        "spring.datasource.password=" + System.getenv("CHRONOS_DB_PASSWORD"));
    }

    @Test
    void executesSpringBeansAgainstPostgres() {
        host().run(app -> {
            var driver = app.getBean(ManualDriver.class);
            assertThat(app).hasSingleBean(ChronosClient.class);
            var client = app.getBean(ChronosClient.class);
            happyPath(client, driver);
            failurePaths(client, driver);
            rejectsDuplicateFinish(client, driver, app.getBean(WorkflowStore.class));
        });
    }

    private void happyPath(ChronosClient client, ManualDriver driver) {
        var id = client.start(request("hello"));
        assertThat(driver.tick(id).orElseThrow().currentStep()).contains("B");
        assertThat(driver.tick(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(driver.tick(id)).isEmpty();
        assertThat(client.history(id, -1, 10)).extracting(ChronosClient.RunEvent::kind)
                .containsExactly("WORKFLOW_STARTED", "TASK_CLAIMED", "STEP_SUCCEEDED",
                        "TASK_CLAIMED", "STEP_SUCCEEDED");
    }

    private void failurePaths(ChronosClient client, ManualDriver driver) {
        var retry = client.start(request("retry"));
        assertThat(driver.tick(retry).orElseThrow().nextIndex()).isZero();
        assertThat(driver.tick(retry).orElseThrow().nextIndex()).isOne();
        var failed = client.start(request("reject"));
        assertThat(driver.tick(failed).orElseThrow().status()).isEqualTo(WorkflowStatus.FAILED);
        var uncertain = client.start(request("throw"));
        assertThat(driver.tick(uncertain).orElseThrow().status()).isEqualTo(WorkflowStatus.REVIEW);
        assertThat(client.inspect(uncertain).orElseThrow().failureReason()).contains("Handler threw an exception");
    }

    private void rejectsDuplicateFinish(ChronosClient client, ManualDriver driver, WorkflowStore store) {
        var reserved = client.start(request("hello"));
        var claim = store.reserve(reserved).orElseThrow();
        assertThat(driver.tick(reserved)).isEmpty();
        var result = new StepOutcome.Success("A");
        store.finish(claim, result);
        assertThatThrownBy(() -> store.finish(claim, result)).isInstanceOf(IllegalStateException.class);
        assertThat(client.inspect(reserved).orElseThrow().nextIndex()).isOne();
    }

    @Test
    void queueSkipsVersionsWithMissingHandlers() {
        var v2 = new WorkflowKey(key.name(), 2);
        var unavailable = new WorkflowDefinition(v2, List.of(new StepSpec.Call("A", "missing", RetryPolicy.ONCE)));
        host().withBean("v2", WorkflowDefinition.class, () -> unavailable).run(app -> {
            var driver = app.getBean(ManualDriver.class);
            // Simulate a run submitted by a newer deployment that has the v2 handler.
            var newer = app.getBean(WorkflowStore.class).start(new StartRequest(v2, "newer", Map.of()));
            var client = app.getBean(ChronosClient.class);
            var local = client.start(request("local"));
            assertThat(driver.tickNext().orElseThrow().runId()).isEqualTo(local);
            assertThat(client.inspect(newer).orElseThrow().revision()).isZero();
        });
    }

    @Test
    void queue() {
        host().run(app -> {
            var driver = app.getBean(ManualDriver.class);
            var source = app.getBean(DataSource.class);
            var client = app.getBean(ChronosClient.class);
            var first = client.start(request("first"));
            var second = client.start(request("second"));
            if (System.getProperty("chronos.trace") != null) {
                System.out.printf("Run 1 = %s%nRun 2 = %s%n", first, second);
            }
            skipLockedRun(source, driver, first, second);
            assertThat(client.inspect(first).orElseThrow().revision()).isZero();
            assertThat(next(driver, "Run 1 is free again", first).currentStep()).contains("B");
            assertThat(next(driver, "Run 2 has the older B", second).status()).isEqualTo(WorkflowStatus.COMPLETED);
            assertThat(next(driver, "Only Run 1 remains", first).status()).isEqualTo(WorkflowStatus.COMPLETED);
            assertThat(driver.tickNext()).isEmpty();
            if (System.getProperty("chronos.trace") != null) System.out.println("Queue empty");
        });
    }

    // Keep a separate connection open so a blocked queue query would time out.
    private void skipLockedRun(DataSource source, ManualDriver driver, UUID first, UUID second) throws SQLException {
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM chronos.workflow_run WHERE id=? FOR UPDATE")) {
                lock.setObject(1, first);
                lock.executeQuery().close();
                assertThat(next(driver, "Run 1 is locked", second).currentStep()).contains("B");
            } finally {
                connection.rollback();
            }
        }
    }

    private ChronosClient.RunView next(ManualDriver driver, String reason, UUID expected) {
        if (System.getProperty("chronos.trace") != null) System.out.println("\ndriver.tickNext()   " + reason);
        var view = driver.tickNext().orElseThrow();
        assertThat(view.runId()).isEqualTo(expected);
        if (System.getProperty("chronos.trace") != null) {
            System.out.printf("   %s   index=%d   status=%s%n", view.runId(), view.nextIndex(), view.status());
        }
        return view;
    }

    @Test
    @EnabledIfSystemProperty(named = "chronos.trace", matches = "hello|retry|reject|throw")
    void trace() {
        host().run(app -> {
            var driver = app.getBean(ManualDriver.class);
            var client = app.getBean(ChronosClient.class);
            var input = System.getProperty("chronos.trace");
            var id = client.start(request(input));
            System.out.printf("Run %s   input=%s%n", id, input);
            long last = -1;
            for (int tick = 0; tick <= 3; tick++) {
                if (tick > 0) System.out.printf("%ndriver.tick #%d%n", tick);
                var view = tick == 0 ? client.inspect(id) : driver.tick(id);
                if (view.isEmpty()) break;
                var run = view.get();

                System.out.println("   Events saved in PostgreSQL");
                for (var event : client.history(id, last, 10)) {
                    System.out.printf("     rev %d   %-18s %s%n", event.sequence(), event.kind(), event.stepId().orElse(""));
                }
                System.out.printf("   index=%d  status=%s  step=%s%n", run.nextIndex(), run.status(),
                        run.currentStep().orElse("-"));
                run.failureReason().ifPresent(reason -> System.out.println("   reason=" + reason));
                if (run.status() != WorkflowStatus.ACTIVE) break;
                last = run.revision();
            }
        });
    }
}
