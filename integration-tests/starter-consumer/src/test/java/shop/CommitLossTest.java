package shop;

import dev.chronos.api.ChronosClient;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import shop.StarterConsumerTest.Checkout;

import static org.assertj.core.api.Assertions.*;

class CommitLossTest {
    enum Disconnect { BEFORE_COMMIT, AFTER_COMMIT }

    // Close a real, unpooled PostgreSQL session on either side of COMMIT.
    // The caller gets exactly the same exception in both cases.
    static class UnreliableSource extends DriverManagerDataSource {
        private final AtomicReference<Disconnect> fault = new AtomicReference<>();

        UnreliableSource() {
            super("jdbc:postgresql://127.0.0.1:" + Integer.parseInt(System.getenv("AUDIT_PORT")) + "/audit",
                    "postgres", System.getenv("AUDIT_PASSWORD"));
        }

        @Override
        public Connection getConnection() throws SQLException {
            var real = super.getConnection();
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("commit")) {
                            var point = fault.getAndSet(null);
                            if (point != null) {
                                if (point == Disconnect.AFTER_COMMIT) real.commit();
                                real.close();
                                throw new SQLTransientConnectionException("Commit outcome unknown", "08007");
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException ex) {
                            throw ex.getCause();
                        }
                    });
        }
    }

    @ParameterizedTest
    @EnumSource(Disconnect.class)
    void replayTheWholeBusinessCommandWithTheSameKey(Disconnect point) {
        var source = new UnreliableSource();
        new ApplicationContextRunner().withUserConfiguration(StarterConsumerTest.Shop.class)
                .withBean(DataSource.class, () -> source).run(app -> {
            var client = app.getBean(ChronosClient.class);
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var db = app.getBean(JdbcTemplate.class);
            db.execute("CREATE TABLE IF NOT EXISTS purchases (id uuid PRIMARY KEY)");
            var key = UUID.randomUUID();
            var tentative = new AtomicReference<UUID>();
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                db.update("INSERT INTO purchases VALUES (?)", key);
                tentative.set(client.start(Checkout.class, key.toString(), "checkout"));
                source.fault.set(point);
            })).isInstanceOf(DataAccessException.class)
                    // Spring may report the failed rollback on the closed connection instead.
                    .rootCause().isInstanceOfSatisfying(SQLException.class,
                            failure -> assertThat(failure.getSQLState()).startsWith("08"));
            assertThat(source.fault.get()).isNull();
            assertThat(tentative.get()).isNotNull();

            boolean saved = point == Disconnect.AFTER_COMMIT;
            assertThat(client.inspect(tentative.get()).isPresent()).isEqualTo(saved);
            assertThat(db.queryForObject("SELECT EXISTS(SELECT 1 FROM purchases WHERE id=?)", Boolean.class, key))
                    .isEqualTo(saved);
            var recovered = tx.execute(status -> {
                db.update("INSERT INTO purchases VALUES (?) ON CONFLICT DO NOTHING", key);
                return client.start(Checkout.class, key.toString(), "checkout");
            });
            assertThat(recovered.equals(tentative.get())).isEqualTo(saved);
            assertThat(client.history(recovered, -1, 10)).hasSize(1);
            assertThat(db.queryForList("SELECT id FROM chronos.workflow_run WHERE business_key=?",
                    UUID.class, key.toString())).containsExactly(recovered);
            assertThat(db.queryForList("SELECT id FROM purchases WHERE id=?", UUID.class, key)).containsExactly(key);
        });
    }
}
