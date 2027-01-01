package dev.chronos.boot;

import dev.chronos.api.*;
import dev.chronos.boot.annotation.Idempotent;
import dev.chronos.boot.annotation.Retry;
import dev.chronos.boot.annotation.Step;
import dev.chronos.boot.annotation.Workflow;
import dev.chronos.boot.workflow.AnnotatedWorkflows;
import dev.chronos.core.StepOutcome;
import dev.chronos.core.WorkflowStatus;
import dev.chronos.engine.store.WorkflowStore;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.*;

@EnabledIfSystemProperty(named = "chronos.integration", matches = "true")
class AutomaticIdempotencyTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {}

    private final ApplicationContextRunner host = new ApplicationContextRunner()
            .withUserConfiguration(Host.class)
            .withPropertyValues("spring.datasource.url=jdbc:postgresql://127.0.0.1:55432/chronos",
                    "spring.datasource.username=chronos",
                    "spring.datasource.password=" + System.getenv("CHRONOS_DB_PASSWORD"));

    record Credit(UUID wallet, int amount) {}

    @Workflow(name = "wallet-credit")
    static class Wallet {
        private final JdbcTemplate db;
        Wallet(JdbcTemplate db) { this.db = db; }

        @Step(order = 1)
        @Retry(maxAttempts = 2)
        @Idempotent
        @Transactional
        public String credit(Credit input) {
            String result = UUID.randomUUID().toString();
            db.update("INSERT INTO public.test_credits VALUES (?, ?, ?)", input.wallet(), input.amount(), result);
            return result;
        }
    }

    @Test
    void restart() {
        var hostWithWallet = host.withBean(Wallet.class);
        var wallet = UUID.randomUUID();
        var run = new AtomicReference<UUID>();
        hostWithWallet.run(app -> {
            var db = app.getBean(JdbcTemplate.class);
            // No uniqueness constraint. A duplicate really would credit the account twice.
            db.execute("CREATE TABLE IF NOT EXISTS public.test_credits(wallet uuid, amount int, result text)");
            var client = app.getBean(ChronosClient.class);
            run.set(client.startFresh(Wallet.class, new Credit(wallet, 500)));
            var task = app.getBean(WorkflowStore.class).reserve(run.get()).orElseThrow();
            var step = app.getBean(AnnotatedWorkflows.class).activities().getFirst();
            assertThat(step.execute(task.context())).isInstanceOf(StepOutcome.Success.class);
            assertThat(client.output(run.get(), "credit", String.class)).isEmpty();
            trace("Run " + run.get() + "   Credit committed. Stop before finish.");
            // Deliberately omit finish and close Spring.
        });
        hostWithWallet.run(app -> {
            var driver = app.getBean(ManualDriver.class);
            var db = app.getBean(JdbcTemplate.class);
            var client = app.getBean(ChronosClient.class);
            var result = db.queryForObject("SELECT result FROM public.test_credits WHERE wallet=?", String.class, wallet);
            db.update("UPDATE chronos.workflow_task SET lease_until=now() WHERE run_id=?", run.get());
            assertThat(driver.tick(run.get()).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
            assertThat(client.output(run.get(), "credit", String.class)).contains(result);
            assertThat(db.queryForObject("SELECT sum(amount) FROM public.test_credits WHERE wallet=?", Long.class, wallet))
                    .isEqualTo(500L);
            trace("New Spring context   Replayed " + result + "   Total credited = 500   COMPLETED");
            db.update("DELETE FROM public.test_credits WHERE wallet=?", wallet);
        });
    }

    @Workflow(name = "retry-write")
    static class RetryWrite {
        private final JdbcTemplate db;
        RetryWrite(JdbcTemplate db) { this.db = db; }

        @Step(order = 1)
        @Idempotent
        @Retry(maxAttempts = 2)
        public void save(String input, ActivityContext ctx) {
            db.update("INSERT INTO public.test_writes VALUES (?)", input);
            if (ctx.attempt() == 1) throw new RetryableStepException("retry");
        }
    }

    @Test
    void retryRollsBackBothChangesAndVoidSuccessCommits() {
        host.withBean(RetryWrite.class).run(app -> {
            var driver = app.getBean(ManualDriver.class);
            var db = app.getBean(JdbcTemplate.class);
            db.execute("CREATE TABLE IF NOT EXISTS public.test_writes(value text)");
            var key = UUID.randomUUID().toString();
            var client = app.getBean(ChronosClient.class);
            var id = client.startFresh(RetryWrite.class, key);
            String receipts = "SELECT count(*) FROM chronos.operation_receipt r JOIN chronos.workflow_task t ON r.operation_id=t.id WHERE t.run_id=?";
            String writes = "SELECT count(*) FROM public.test_writes WHERE value=?";
            assertThat(driver.tick(id).orElseThrow().status()).isEqualTo(WorkflowStatus.ACTIVE);
            assertThat(db.queryForObject(receipts, Integer.class, id)).isZero();
            assertThat(db.queryForObject(writes, Integer.class, key)).isZero();
            assertThat(driver.tick(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
            assertThat(db.queryForObject(receipts, Integer.class, id)).isOne();
            assertThat(db.queryForObject(writes, Integer.class, key)).isOne();
            db.update("DELETE FROM public.test_writes WHERE value=?", key);
        });
    }

    @Workflow(name = "remote-charge")
    static class Remote {
        final List<UUID> requests = new ArrayList<>();
        final Map<UUID, String> charges = new HashMap<>();

        @Step(order = 1)
        @Retry(maxAttempts = 3)
        @Idempotent(mode = Idempotent.Mode.EXTERNAL)
        public String charge(String input, ActivityContext context) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            var key = context.operationId();
            requests.add(key);
            var result = charges.computeIfAbsent(key, ignored -> UUID.randomUUID().toString());
            if (requests.size() == 1) throw new RetryableStepException("lost response");
            return result;
        }
    }

    @Test
    void receiverDeduplicatesLostResponseThenLocalReceiptSkipsRemoteCall() {
        host.withBean(Remote.class).run(app -> {
            var driver = app.getBean(ManualDriver.class);
            var client = app.getBean(ChronosClient.class);
            var id = client.startFresh(Remote.class, "order");
            assertThat(driver.tick(id).orElseThrow().status()).isEqualTo(WorkflowStatus.ACTIVE);
            var task = app.getBean(WorkflowStore.class).reserve(id).orElseThrow();
            var step = app.getBean(AnnotatedWorkflows.class).activities().getFirst();
            assertThat(step.execute(task.context())).isInstanceOf(StepOutcome.Success.class);
            app.getBean(JdbcTemplate.class).update("UPDATE chronos.workflow_task SET lease_until=now() WHERE run_id=?", id);
            assertThat(driver.tick(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
            var remote = app.getBean(Remote.class);
            UUID key = task.context().operationId();
            assertThat(remote.requests).containsExactly(key, key);
            assertThat(remote.charges).hasSize(1);
            assertThat(client.output(id, "charge", String.class)).contains(remote.charges.get(key));
        });
    }

    static class Ledger {
        private final JdbcTemplate db;
        Ledger(JdbcTemplate db) { this.db = db; }

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public void independent(String key) {
            db.update("INSERT INTO test_ledger VALUES (?, 'independent')", key);
        }

        @Transactional(propagation = Propagation.NESTED)
        public void savepoint(String key) {
            db.update("INSERT INTO test_ledger VALUES (?, 'savepoint')", key);
        }
    }

    @Workflow(name = "nested")
    static class NestedWrite {
        private final Ledger ledger;
        NestedWrite(Ledger ledger) { this.ledger = ledger; }

        @Step(order = 1)
        @Idempotent
        @Retry(maxAttempts = 2)
        public void write(String key, ActivityContext context) {
            ledger.savepoint(key);
            if (key.startsWith("escape")) ledger.independent(key);
            if (key.startsWith("escape-success")) return;
            if (context.attempt() == 1) throw new RetryableStepException("retry");
        }
    }

    @Test
    void independentlyCommittedEffectsRequireReviewWhileSavepointsCanRetry() {
        host.withBean(Ledger.class).withBean(NestedWrite.class).run(app -> {
            var db = app.getBean(JdbcTemplate.class);
            db.execute("CREATE TABLE IF NOT EXISTS test_ledger(id text, kind text)");
            var client = app.getBean(ChronosClient.class);
            var driver = app.getBean(ManualDriver.class);
            var key = "escape-" + UUID.randomUUID();
            var run = client.startFresh(NestedWrite.class, key);
            var review = driver.tick(run).orElseThrow();
            assertThat(review.status()).isEqualTo(WorkflowStatus.REVIEW);
            assertThat(review.failureReason().orElseThrow()).contains("Receipt transaction suspended");
            assertThat(driver.tick(run)).isEmpty();
            var task = app.getBean(WorkflowOperator.class).blocked(run).orElseThrow();
            assertThat(db.queryForObject("SELECT count(*) FROM chronos.operation_receipt WHERE operation_id=?",
                    Integer.class, task.operationId())).isZero();
            String query = "SELECT kind FROM test_ledger WHERE id=?";
            assertThat(db.queryForList(query, String.class, key)).containsExactly("independent");

            var returned = "escape-success-" + UUID.randomUUID();
            var unsafe = client.startFresh(NestedWrite.class, returned);
            assertThat(driver.tick(unsafe).orElseThrow().status()).isEqualTo(WorkflowStatus.REVIEW);
            assertThat(db.queryForList(query, String.class, returned)).containsExactly("independent");

            var safe = UUID.randomUUID().toString();
            var other = client.startFresh(NestedWrite.class, safe);
            assertThat(driver.tick(other).orElseThrow().status()).isEqualTo(WorkflowStatus.ACTIVE);
            assertThat(db.queryForList(query, String.class, safe)).isEmpty();
            assertThat(driver.tick(other).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPLETED);
            assertThat(db.queryForList(query, String.class, safe)).containsExactly("savepoint");
            db.update("DELETE FROM test_ledger WHERE id IN (?, ?, ?)", key, safe, returned);
        });
    }

    @Workflow(name = "unsafe")
    static class IncompatibleIsolation {
        @Step(order = 1)
        @Idempotent
        @Transactional(isolation = Isolation.SERIALIZABLE)
        public void credit(String input) {}
    }

    @Workflow(name = "unsafe")
    static class MissingKey {
        @Step(order = 1)
        @Idempotent(mode = Idempotent.Mode.EXTERNAL)
        public void charge(String input) {}
    }

    @Workflow(name = "unsafe")
    static class IndependentCommit {
        @Step(order = 1)
        @Idempotent
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public void credit(String input) {}
    }

    @Test
    void rejectsUnsafeContractsAtStartup() {
        host.withBean(MissingKey.class).run(app ->
                assertThat(app.getStartupFailure()).hasStackTraceContaining("EXTERNAL requires ActivityContext"));
        host.withBean(IncompatibleIsolation.class).run(app ->
                assertThat(app.getStartupFailure()).hasStackTraceContaining("default writable REQUIRED"));
        host.withBean(IndependentCommit.class).run(app ->
                assertThat(app.getStartupFailure()).hasStackTraceContaining("default writable REQUIRED"));
    }

    private void trace(String message) {
        if ("idempotency".equals(System.getProperty("chronos.trace"))) System.out.println(message);
    }
}
