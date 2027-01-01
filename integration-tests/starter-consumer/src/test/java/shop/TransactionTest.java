package shop;

import dev.chronos.api.*;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import shop.StarterConsumerTest.Checkout;

import static dev.chronos.core.WorkflowStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class TransactionTest {
    private final ApplicationContextRunner host = StarterConsumerTest.host;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentStartsWaitForTheWinningTransaction(boolean rollback) {
        host.run(app -> {
            var client = app.getBean(ChronosClient.class);
            var db = app.getBean(JdbcTemplate.class);
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var key = UUID.randomUUID().toString();
            var second = new AtomicReference<Future<UUID>>();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var first = tx.execute(status -> {
                    var id = client.start(Checkout.class, key, "same");
                    var pid = new CompletableFuture<Integer>();
                    second.set(pool.submit(() -> tx.execute(other -> {
                        db.execute("SET LOCAL lock_timeout = '10s'");
                        pid.complete(db.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        return client.start(Checkout.class, key, "same");
                    })));
                    // Observe the real database lock before allowing the first transaction to finish.
                    var competitor = pid.orTimeout(5, TimeUnit.SECONDS).join();
                    await().pollInSameThread().atMost(Duration.ofSeconds(5)).until(() ->
                            db.queryForObject("SELECT pg_backend_pid() = ANY(pg_blocking_pids(?))",
                                    Boolean.class, competitor));
                    if (rollback) status.setRollbackOnly();
                    return id;
                });
                var winner = second.get().get(12, TimeUnit.SECONDS);
                if (rollback) assertThat(client.inspect(first)).isEmpty();
                else assertThat(winner).isEqualTo(first);
                assertThat(client.history(winner, -1, 10)).hasSize(1);
                assertThat(db.queryForList("SELECT id FROM chronos.workflow_run WHERE business_key=?", UUID.class, key))
                        .containsExactly(winner);
                assertThat(db.queryForObject("SELECT count(*) FROM chronos.workflow_task WHERE run_id=?",
                        Integer.class, winner)).isOne();
                assertThatThrownBy(() -> client.start(Checkout.class, key, "different"))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        });
    }

    @Test
    void approvalAndCancellationRollBackWithTheirHistoryAndCanBeResubmitted() {
        host.run(app -> {
            var client = app.getBean(ChronosClient.class);
            var driver = app.getBean(ManualDriver.class);
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var id = client.startFresh(Checkout.class, "approval");
            driver.tick(id);
            var before = client.history(id, -1, 20);
            tx.executeWithoutResult(status -> {
                assertThat(client.deliver(id, "approved", "approval", Map.of())).isEqualTo(SignalDisposition.CONSUMED);
                assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(ACTIVE);
                status.setRollbackOnly();
            });
            assertThat(client.history(id, -1, 20)).isEqualTo(before);
            assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(WAITING);
            var delivery = tx.execute(status -> client.deliver(id, "approved", "approval", Map.of()));
            assertThat(delivery).isEqualTo(SignalDisposition.CONSUMED);
            tx.executeWithoutResult(status -> {
                client.cancel(id, "cancel");
                assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(CANCELLED);
                status.setRollbackOnly();
            });
            assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(ACTIVE);
            tx.executeWithoutResult(status -> client.cancel(id, "cancel"));
            client.cancel(id, "cancel");
            assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(CANCELLED);
            assertThat(driver.tick(id)).isEmpty();
        });
    }

    @Test
    void bothReviewPathsPreserveBlockedTaskAndEvidenceOnRollback() {
        host.run(app -> {
            var client = app.getBean(ChronosClient.class);
            var operator = app.getBean(WorkflowOperator.class);
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var id = client.startFresh(Checkout.class, "uncertain");
            app.getBean(ManualDriver.class).tick(id);
            var task = operator.blocked(id).orElseThrow();
            var before = client.history(id, -1, 20);
            var decision = new ReviewDecision(task.revision(), "ops", "case 11",
                    ReviewDecision.Result.CONFIRMED_NO_EFFECT, Map.of());
            tx.executeWithoutResult(status -> {
                operator.resolve(id, decision);
                assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(FAILED);
                status.setRollbackOnly();
            });
            tx.executeWithoutResult(status -> {
                operator.confirmSuccess(id, task.revision(), "ops", "case 11", "receipt");
                assertThat(client.output(id, "reserve", String.class)).contains("receipt");
                status.setRollbackOnly();
            });
            assertThat(operator.blocked(id)).contains(task);
            assertThat(client.output(id, "reserve", String.class)).isEmpty();
            assertThat(client.history(id, -1, 20)).isEqualTo(before);
            tx.executeWithoutResult(status -> operator.resolve(id, decision));
            assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(FAILED);
        });
    }

    @Test
    void catchingAConflictingWriteCannotCommitPartialChanges() {
        host.run(app -> {
            var client = app.getBean(ChronosClient.class);
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var id = client.startFresh(Checkout.class, "conflict");
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                client.deliver(id, "approved", "same", Map.of("by", "Alice"));
                assertThatThrownBy(() -> client.deliver(id, "approved", "same", Map.of("by", "Bob")))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThat(status.isRollbackOnly()).isTrue();
            })).isInstanceOf(UnexpectedRollbackException.class);
            assertThat(client.deliver(id, "approved", "same", Map.of("by", "Bob")))
                    .isEqualTo(SignalDisposition.BUFFERED);
        });
    }

    @Test
    void savepointRollbackAndIndependentCommitHaveDifferentLifetimes() {
        host.run(app -> {
            var client = app.getBean(ChronosClient.class);
            var manager = app.getBean(PlatformTransactionManager.class);
            var nested = new TransactionTemplate(manager);
            nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
            var independent = new TransactionTemplate(manager);
            independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            var tx = new TransactionTemplate(manager);
            var survivor = tx.execute(status -> {
                var id = client.startFresh(Checkout.class, "outer");
                nested.executeWithoutResult(inner -> {
                    client.cancel(id, "cancel");
                    inner.setRollbackOnly();
                });
                assertThat(client.inspect(id).orElseThrow().status()).isEqualTo(ACTIVE);
                var committed = independent.execute(other -> client.startFresh(Checkout.class, "inner"));
                status.setRollbackOnly();
                return committed;
            });
            assertThat(client.inspect(survivor)).isPresent();
            tx.setReadOnly(true);
            tx.executeWithoutResult(status -> {
                assertThatThrownBy(() -> client.cancel(survivor, "cancel"))
                        .isInstanceOf(IllegalTransactionStateException.class);
                assertThatThrownBy(() -> client.deliver(survivor, "approved", "event", Map.of()))
                        .isInstanceOf(IllegalTransactionStateException.class);
                assertThatThrownBy(() -> app.getBean(ManualDriver.class).tick(survivor))
                        .isInstanceOf(IllegalStateException.class);
            });
        });
    }
}
