package dev.chronos;

import dev.chronos.api.*;
import dev.chronos.boot.annotation.*;
import dev.chronos.jdbc.ChronosSchema;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static dev.chronos.core.WorkflowStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class LongWorkflowTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {}

    private final ApplicationContextRunner host = new ApplicationContextRunner()
            .withUserConfiguration(Host.class)
            .withPropertyValues("spring.datasource.url=jdbc:postgresql://127.0.0.1:55432/chronos",
                    "spring.datasource.username=chronos",
                    "spring.datasource.password=" + System.getenv("CHRONOS_DB_PASSWORD"));

    @Workflow(name = "approval-flow")
    static class Order {
        final List<String> released = new ArrayList<>();

        @Step(order = 1)
        public String reserve(String order) { return "hold-" + order; }

        @Step(order = 2)
        @Await(id = "approval", signal = "approved", timeout = "2d")
        public String ship(String order, ActivityContext ctx) {
            return ctx.outputs().get("approval").get("by");
        }

        @Compensate("reserve")
        @Retry(maxAttempts = 2)
        @Idempotent
        public void release(String order, @FromStep("reserve") String hold) {
            released.add(hold);
        }
    }

    @Test
    void approval() {
        var run = new AtomicReference<UUID>();
        var orders = host.withBean(Order.class);
        orders.run(app -> {
            ChronosSchema.migrate(app.getBean(DataSource.class));
            var client = app.getBean(ChronosClient.class);
            var id = client.start(Order.class, "O42");
            run.set(id);
            assertThat(client.tick(id).orElseThrow().status()).isEqualTo(WAITING);
            assertThat(client.tick(id)).isEmpty();
            trace("Run " + id + "   reserve succeeded   WAITING for approval");
        });
        orders.run(app -> {
            var client = app.getBean(ChronosClient.class);
            var id = run.get();
            assertThat(client.inspect(id).orElseThrow().currentStep()).contains("approval");
            client.signal(id, "approved", "delivery-1", Map.of("by", "Alice"));
            client.signal(id, "approved", "delivery-1", Map.of("by", "Alice"));
            assertThat(client.tick(id).orElseThrow().status()).isEqualTo(COMPLETED);
            assertThat(client.output(id, "ship", String.class)).contains("Alice");
            assertThat(client.history(id, -1, 20)).extracting(ChronosClient.RunEvent::kind)
                    .containsExactly("WORKFLOW_STARTED", "TASK_CLAIMED", "STEP_SUCCEEDED",
                            "SIGNAL_CONSUMED", "TASK_CLAIMED", "STEP_SUCCEEDED");
            trace("Restart   same approval delivered twice   ship ran once   COMPLETED");

            var cancelled = client.start(Order.class, "O43");
            client.tick(cancelled);
            client.cancel(cancelled, "cancel-43");
            client.signal(cancelled, "approved", "late", Map.of());
            assertThat(client.inspect(cancelled).orElseThrow().currentStep()).contains("release");
            assertThat(client.tick(cancelled).orElseThrow().status()).isEqualTo(CANCELLED);
            assertThat(app.getBean(Order.class).released).containsExactly("hold-O43");
            trace("Second run   cancelled while waiting   release(hold-O43)   CANCELLED");
        });
    }

    @Workflow(name = "timer-flow")
    static class Reminder {
        @Step(order = 1)
        @Await(id = "delay", timeout = "150ms")
        public String remind(String input) { return input; }
    }

    @Test
    void workerWakesTimerWithoutManualTicks() {
        host.withBean(Reminder.class).withPropertyValues("chronos.worker.enabled=true",
                "chronos.worker.poll-interval=30ms").run(app -> {
            var client = app.getBean(ChronosClient.class);
            var id = client.start(Reminder.class, "due");
            await().untilAsserted(() -> assertThat(client.output(id, "remind", String.class)).contains("due"));
            assertThat(client.history(id, -1, 10)).extracting(ChronosClient.RunEvent::kind)
                    .containsExactly("WORKFLOW_STARTED", "TIMER_FIRED", "TASK_CLAIMED", "STEP_SUCCEEDED");
        });
    }

    private void trace(String message) {
        if ("approval".equals(System.getProperty("chronos.trace"))) System.out.println(message);
    }
}
