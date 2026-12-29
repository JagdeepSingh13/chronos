package dev.chronos.jdbc;

import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Receiver-side deduplication for writes in the supplied PostgreSQL transaction.
 * The callback must use the provided template. Remote calls cannot participate.
 */
public final class JdbcIdempotency {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final JsonMapper json = JsonMapper.builder().build();

    public JdbcIdempotency(DataSource source) {
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new JdbcTransactionManager(source));
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Map<String, String> once(UUID operationId, String operation, Map<String, String> input,
                                    Function<JdbcTemplate, Map<String, String>> effect) {
        if (operation.isBlank()) 
            throw new IllegalArgumentException("Missing operation name");

        var request = json.writeValueAsString(Map.copyOf(input));

        return transaction.execute(tx -> {
            // The primary key makes concurrent duplicates wait for the first writer's commit or rollback.
            int inserted = jdbc.update("""
                    INSERT INTO chronos.operation_receipt(operation_id, operation, input)
                    VALUES (?, ?, ?::jsonb) ON CONFLICT (operation_id) DO NOTHING
                    """, operationId, operation, request);
            if (inserted == 0) return replay(operationId, operation, request);

            var output = Map.copyOf(effect.apply(jdbc));

            int saved = jdbc.update("""
                    UPDATE chronos.operation_receipt SET output=?::jsonb WHERE operation_id=?
                    """, json.writeValueAsString(output), operationId);
            if (saved != 1) 
                throw new IllegalStateException("Missing operation receipt");

            return output;
        });
    }

    private Map<String, String> replay(UUID id, String operation, String request) {
        return jdbc.queryForObject("""
                SELECT operation=? AND input=?::jsonb AS matches, output
                FROM chronos.operation_receipt WHERE operation_id=?
                """, (rs, n) -> {
            if (!rs.getBoolean("matches")) 
                throw new IllegalArgumentException("Conflicting operation ID");
            
            return Map.copyOf(json.readValue(rs.getString("output"), new TypeReference<Map<String, String>>() {}));
        }, operation, request, id);
    }

}
