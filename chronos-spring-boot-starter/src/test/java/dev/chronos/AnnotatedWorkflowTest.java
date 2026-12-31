package dev.chronos;

import dev.chronos.api.ChronosClient;
import dev.chronos.api.ManualDriver;
import dev.chronos.boot.annotation.EnableChronos;
import dev.chronos.boot.worker.ChronosWorker;
import dev.chronos.core.WorkflowStatus;
import dev.chronos.orders.OrderWorkflow;
import dev.chronos.orders.OrderWorkflow.*;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.*;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class AnnotatedWorkflowTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @ComponentScan(basePackageClasses = OrderWorkflow.class)
    static class Host {
        @Bean
        PricingService pricing() {
            return quantity -> {
                // @Transactional must still work on a step invoked through the Spring proxy.
                assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
                if (quantity < 0) throw new IllegalStateException("private pricing details");
                return quantity * 250;
            };
        }
    }

    private final ApplicationContextRunner host = new ApplicationContextRunner()
            .withUserConfiguration(Host.class)
            .withPropertyValues("spring.datasource.url=jdbc:postgresql://127.0.0.1:55432/chronos",
                    "spring.datasource.username=chronos",
                    "spring.datasource.password=" + System.getenv("CHRONOS_DB_PASSWORD"));

    @Configuration(proxyBeanMethods = false)
    @EnableChronos
    static class ExplicitImport {}

    @Test
    void freshStartsHaveDifferentIdsAndAnUnexpectedFailureStopsForReview() {
        host.withUserConfiguration(ExplicitImport.class).run(app -> {
            var driver = app.getBean(ManualDriver.class);
            assertThat(app).doesNotHaveBean(ChronosWorker.class);
            assertThat(app).hasSingleBean(ChronosClient.class);
            var chronos = app.getBean(ChronosClient.class);
            var order = new Order("invalid", -1);
            var first = chronos.startFresh(OrderWorkflow.class, order);
            var second = chronos.startFresh(OrderWorkflow.class, order);
            assertThat(first).isNotEqualTo(second);
            for (var id : java.util.List.of(first, second)) {
                var run = driver.tick(id).orElseThrow();
                assertThat(run.status()).isEqualTo(WorkflowStatus.REVIEW);
                assertThat(run.failureReason()).contains("Handler threw an exception");
                assertThat(driver.tick(id)).isEmpty();
            }
        });
    }

    @Test
    void workerDrivesAnnotatedStepsAndRetryWithoutTicks() {
        host.withPropertyValues("chronos.worker.enabled=true", "chronos.worker.poll-interval=40ms").run(app -> {
            var chronos = app.getBean(ChronosClient.class);
            var id = chronos.startFresh(OrderWorkflow.class, new Order("automatic", 2));
            org.awaitility.Awaitility.await().untilAsserted(() ->
                    assertThat(chronos.output(id, "issue", Receipt.class)).contains(new Receipt("automatic", 500)));
            assertThat(chronos.inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
        });
    }

    @Test
    void annotations() {
        var order = new Order("O-42", 3);
        var key = UUID.randomUUID().toString();
        var savedId = new AtomicReference<UUID>();
        host.run(app -> {
            var driver = app.getBean(ManualDriver.class);
            var chronos = app.getBean(ChronosClient.class);
            var id = chronos.start(OrderWorkflow.class, key, order);
            savedId.set(id);
            assertThat(chronos.start(OrderWorkflow.class, key, order)).isEqualTo(id);
            assertThatThrownBy(() -> chronos.start(OrderWorkflow.class, key, new Order("O-42", 4)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> chronos.startFresh(OrderWorkflow.class, "wrong type"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(chronos.output(id, "quote", Quote.class)).isEmpty();
            trace("Run " + id + "   input=" + order);
            assertThat(driver.tick(id).orElseThrow().currentStep()).contains("issue");
            var quote = chronos.output(id, "quote", Quote.class).orElseThrow();
            assertThat(quote).isEqualTo(new Quote(750));
            trace("1   quote saved   " + quote);
        });

        host.run(app -> {
            var driver = app.getBean(ManualDriver.class);
            var chronos = app.getBean(ChronosClient.class);
            var id = savedId.get();
            trace("    New Spring context, same PostgreSQL database");
            assertThat(driver.tick(id).orElseThrow().nextIndex()).isOne();
            assertThat(chronos.output(id, "issue", Receipt.class)).isEmpty();
            trace("2   issue busy    RETRY_SCHEDULED");
            assertThat(driver.tick(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
            var receipt = chronos.output(id, "issue", Receipt.class).orElseThrow();
            assertThat(receipt).isEqualTo(new Receipt("O-42", 750));
            assertThat(chronos.history(id, -1, 10)).extracting(ChronosClient.RunEvent::kind)
                    .containsExactly("WORKFLOW_STARTED", "TASK_CLAIMED", "STEP_SUCCEEDED",
                            "TASK_CLAIMED", "RETRY_SCHEDULED", "TASK_CLAIMED", "STEP_SUCCEEDED");
            trace("3   issue saved   " + receipt + "   COMPLETED");
        });
    }

    private void trace(String line) {
        if ("annotations".equals(System.getProperty("chronos.trace"))) System.out.println(line);
    }
}
