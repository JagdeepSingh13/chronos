package dev.chronos.jdbc;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

public final class ChronosSchema {

    private ChronosSchema() {}

    public static void migrate(DataSource source) {
        Flyway.configure()
            .dataSource(source)
            .schemas("chronos")
            .locations("classpath:chronos/migration")
            .load()
            .migrate();
    }

}
