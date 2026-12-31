package dev.chronos.jdbc;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

public final class ChronosSchema {

    private ChronosSchema() {}

    /** Check the tables and version-specific columns without requiring Flyway ownership or DDL privileges. */
    public static void validate(DataSource source) {
        try {
            new JdbcTemplate(source).execute("""
                    SELECT r.plan, r.original_failure, t.idempotent, t.effect_unknown, e.detail, w.step_id, s.disposition, o.output
                    FROM chronos.workflow_run r, chronos.workflow_task t, chronos.run_event e,
                         chronos.workflow_wait w, chronos.run_signal s, chronos.operation_receipt o
                    WHERE false
                    """);
        } catch (DataAccessException ex) {
            throw new IllegalStateException("Cannot read Chronos schema. Apply migrations through V4 "
                    + "or set chronos.schema.initialize=true and check database permissions.", ex);
        }
    }

    public static void migrate(DataSource source) {
        Flyway.configure()
            .dataSource(source)
            .schemas("chronos")
            .locations("classpath:chronos/migration")
            .load()
            .migrate();
    }

}
