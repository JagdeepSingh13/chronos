package shop;

import dev.chronos.api.*;
import dev.chronos.boot.annotation.*;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static dev.chronos.core.WorkflowStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** Exercise installed JARs with Boot discovery and a disposable PostgreSQL database. */
class StarterConsumerTest {
    @SpringBootApplication
    static class Shop {}

    @Workflow(name = "checkout")
    static class Checkout {
        @Step(order = 1)
        public String reserve(String order) {
            if (order.equals("uncertain")) throw new IllegalStateException();
            return "reserved";
        }

        @Step(order = 2)
        @Await(id = "approval", signal = "approved", timeout = "1h")
        public String ship(String order, @FromStep("reserve") String receipt) {
            return receipt + " shipped";
        }
    }

    @Workflow(name = "payment")
    static class Payment {
        final java.util.Set<UUID> charges = new java.util.HashSet<>();

        @Step(order = 1)
        @Retry(maxAttempts = 2)
        @Idempotent(mode = Idempotent.Mode.EXTERNAL)
        public void charge(String order, ActivityContext context) {
            // Model a provider that accepts each key once but loses every response.
            if (order.equals("refused")) throw RetryableStepException.refused("No capacity");
            charges.add(context.operationId());
            throw new RetryableStepException("No reply");
        }
    }

    private final ApplicationContextRunner host = new ApplicationContextRunner()
            .withUserConfiguration(Shop.class)
            .withPropertyValues("spring.datasource.url=jdbc:postgresql://127.0.0.1:"
                    + Integer.parseInt(System.getenv("AUDIT_PORT")) + "/audit",
                    "spring.datasource.username=postgres",
                    "spring.datasource.password=" + System.getenv("AUDIT_PASSWORD"),
                    "chronos.worker.poll-interval=50ms");

    @Test
    void packagedSettingsHaveIdeMetadata() throws Exception {
        var resources = getClass().getClassLoader().getResources("META-INF/spring-configuration-metadata.json");
        var names = new java.util.HashSet<String>();
        while (resources.hasMoreElements()) {
            try (var stream = resources.nextElement().openStream()) {
                var metadata = tools.jackson.databind.json.JsonMapper.builder().build().readTree(stream);
                for (var property : metadata.path("properties")) {
                    String name = property.path("name").asString();
                    if (name.startsWith("chronos.")) {
                        assertThat(property.has("defaultValue")).as(name).isTrue();
                        names.add(name);
                    }
                }
            }
        }
        assertThat(names).containsExactlyInAnyOrder("chronos.schema.initialize", "chronos.worker.enabled",
                "chronos.worker.concurrency", "chronos.worker.poll-interval", "chronos.worker.lease-duration");
    }

    @Test
    void installedStarter() {
        var worker = host.withPropertyValues("chronos.worker.enabled=true");
        var id = new AtomicReference<UUID>();
        worker.run(app -> {
            var client = app.getBean(ChronosClient.class);
            id.set(client.start(Checkout.class, "order-1", "normal"));
            await().until(() -> client.inspect(id.get()).orElseThrow().status() == WAITING);
        });
        worker.run(app -> {
            var client = app.getBean(ChronosClient.class);
            assertThat(client.deliver(id.get(), "approved", "event-1", Map.of())).isEqualTo(SignalDisposition.CONSUMED);
            assertThat(client.deliver(id.get(), "approved", "event-1", Map.of())).isEqualTo(SignalDisposition.DUPLICATE);
            await().untilAsserted(() -> assertThat(client.output(id.get(), "ship", String.class))
                    .contains("reserved shipped"));
            System.out.println("AUDIT installed starter resumed and shipped");
        });

        host.run(app -> {
            var driver = app.getBean(ManualDriver.class);
            var client = app.getBean(ChronosClient.class);
            var db = app.getBean(JdbcTemplate.class);
            db.execute("CREATE TABLE orders (id uuid PRIMARY KEY)");
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var observer = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            observer.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
            var separate = new DriverManagerDataSource(app.getEnvironment().getRequiredProperty("spring.datasource.url"),
                    "postgres", System.getenv("AUDIT_PASSWORD"));
            var foreign = new TransactionTemplate(new JdbcTransactionManager(separate));
            foreign.executeWithoutResult(status -> assertThatThrownBy(() -> client.startFresh(Checkout.class, "foreign"))
                    .isInstanceOf(IllegalTransactionStateException.class));
            var readOnly = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            readOnly.setReadOnly(true);
            readOnly.executeWithoutResult(status -> assertThatThrownBy(() -> client.startFresh(Checkout.class, "read-only"))
                    .isInstanceOf(IllegalTransactionStateException.class));
            var orphan = tx.execute(status -> {
                db.update("INSERT INTO orders VALUES (?)", UUID.randomUUID());
                var run = client.startFresh(Checkout.class, "rollback");
                status.setRollbackOnly();
                return run;
            });
            assertThat(db.queryForObject("SELECT count(*) FROM orders", Integer.class)).isZero();
            assertThat(client.inspect(orphan)).isEmpty();
            assertThat(client.history(orphan, -1, 10)).isEmpty();
            assertThat(db.queryForObject("SELECT count(*) FROM chronos.workflow_task WHERE run_id=?",
                    Integer.class, orphan)).isZero();
            var committed = tx.execute(status -> {
                var run = client.start(Checkout.class, "commit-key", "normal");
                db.update("INSERT INTO orders VALUES (?)", run);
                assertThat(client.inspect(run)).isPresent();
                observer.executeWithoutResult(other -> {
                    assertThat(client.inspect(run)).isEmpty();
                    assertThat(db.queryForObject("SELECT count(*) FROM orders", Integer.class)).isZero();
                });
                return run;
            });
            assertThat(client.inspect(committed)).isPresent();
            assertThat(db.queryForObject("SELECT id FROM orders", UUID.class)).isEqualTo(committed);
            assertThat(client.start(Checkout.class, "commit-key", "normal")).isEqualTo(committed);
            System.out.println("PASS rollback, separate connection visibility and commit");

            var payment = client.startFresh(Payment.class, "charge");
            driver.tick(payment);
            var last = driver.tick(payment).orElseThrow();
            assertThat(last.status()).isEqualTo(REVIEW);
            assertThat(app.getBean(Payment.class).charges).hasSize(1);
            var refused = client.startFresh(Payment.class, "refused");
            driver.tick(refused);
            assertThat(driver.tick(refused).orElseThrow().status()).isEqualTo(FAILED);
            System.out.println("PASS lost replies require review and confirmed refusals fail");

            var blocked = client.startFresh(Checkout.class, "uncertain");
            var review = driver.tick(blocked).orElseThrow();
            assertThat(review.status()).isEqualTo(REVIEW);
            var operator = app.getBean(WorkflowOperator.class);
            var task = operator.blocked(blocked).orElseThrow();
            assertThat(task.stepId()).isEqualTo("reserve");
            assertThat(client.deliver(blocked, "approved", "event-2", Map.of())).isEqualTo(SignalDisposition.BUFFERED);
            var before = client.history(blocked, -1, 20);
            for (var invalid : java.util.List.of(Map.<String,String>of(), Map.of("json", "{"), Map.of("json", "7"))) {
                assertThatThrownBy(() -> operator.resolve(blocked, new ReviewDecision(review.revision(), "ops", "case 47",
                        ReviewDecision.Result.CONFIRMED_SUCCESS, invalid))).isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> operator.confirmSuccess(blocked, task.revision(), "ops", "case 47", 123))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(operator.blocked(blocked)).contains(task);
            assertThat(client.history(blocked, -1, 20)).isEqualTo(before);
            operator.confirmSuccess(blocked, task.revision(), "ops", "case 47", "recovered");
            assertThatThrownBy(() -> operator.confirmSuccess(blocked, task.revision(), "ops", "case 47", "again"))
                    .isInstanceOf(IllegalStateException.class);
            id.set(blocked);
        });
        host.run(app -> {
            var client = app.getBean(ChronosClient.class);
            var driver = app.getBean(ManualDriver.class);
            assertThat(driver.tick(id.get()).orElseThrow().status()).isEqualTo(COMPLETED);
            assertThat(client.output(id.get(), "ship", String.class)).contains("recovered shipped");
            assertThat(client.deliver(id.get(), "approved", "event-3", Map.of())).isEqualTo(SignalDisposition.LATE);
            System.out.println("PASS validated review and approval buffered across restart");
        });
    }
}
