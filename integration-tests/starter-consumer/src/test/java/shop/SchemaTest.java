package shop;

import dev.chronos.api.*;
import dev.chronos.boot.worker.ChronosWorker;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static dev.chronos.core.WorkflowStatus.WAITING;
import static org.assertj.core.api.Assertions.*;

/** One isolated database per historical release. */
class SchemaTest {
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void upgradeAndResume(int version) {
        String url = "jdbc:postgresql://127.0.0.1:" + Integer.parseInt(System.getenv("AUDIT_PORT")) + "/upgrade" + version;
        String password = System.getenv("AUDIT_PASSWORD");
        var source = new DriverManagerDataSource(url, "postgres", password);
        Flyway.configure().dataSource(source).schemas("chronos").locations("classpath:chronos/migration")
                .target(Integer.toString(version)).load().migrate();
        var sql = new JdbcTemplate(source);
        var id = UUID.randomUUID();
        sql.update("""
                INSERT INTO chronos.workflow_run(id,name,definition_version,business_key,input,status)
                VALUES (?,'checkout',1,'old',jsonb_build_object('json',to_jsonb(?::text)),'ACTIVE')
                """, id, "\"old\"");
        sql.update("""
                INSERT INTO chronos.workflow_task(id,run_id,step_index,step_id,state)
                VALUES (?,?,0,'reserve','READY')
                """, UUID.randomUUID(), id);

        var host = new ApplicationContextRunner().withUserConfiguration(StarterConsumerTest.Shop.class)
                .withBean("main", DataSource.class, () -> source, bean -> bean.setPrimary(true))
                .withBean("unused", DataSource.class, DriverManagerDataSource::new);
        // An obsolete opt-out must fail before Flyway can modify this database.
        host.withPropertyValues("chronos.worker.migrate=false").run(app ->
                assertThat(app.getStartupFailure()).hasStackTraceContaining("left unbound"));
        var validate = host.withPropertyValues("chronos.schema.initialize=false");
        validate.run(app -> assertThat(app.getStartupFailure()).hasStackTraceContaining("Apply migrations through V4"));
        host.run(app -> {
            assertThat(app).hasNotFailed().doesNotHaveBean(ChronosWorker.class);
            assertThat(app.getBean(ManualDriver.class).tick(id).orElseThrow().status()).isEqualTo(WAITING);
        });
        validate.run(app -> {
            assertThat(app).hasNotFailed();
            assertThat(app.getBean(ChronosClient.class).output(id, "reserve", String.class)).contains("reserved");
        });
    }
}
