package dev.chronos.jdbc;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Receiver-side deduplication for writes in the supplied PostgreSQL transaction.
 * Spring JDBC operations on the same DataSource join this transaction.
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

    /** A remote request runs outside the receipt transaction. Only the receiver can close the crash gap. */
    public Map<String, String> external(UUID operationId, String operation, Map<String, String> input,
                                        Supplier<Map<String, String>> request) {
        var payload = encodeRequest(operation, input);
        var cached = lookup(operationId, operation, payload);
        if (cached.isPresent()) return cached.get();

        var result = request.get();
        // Overlapping requests may both reach the receiver. Prefer the first committed receipt.
        return recordOnce(operationId, operation, payload, ignored -> result);
    }

    public Map<String, String> once(UUID operationId, String operation, Map<String, String> input,
                                    Function<JdbcTemplate, Map<String, String>> effect) {
        return recordOnce(operationId, operation, encodeRequest(operation, input), effect);
    }

    private String encodeRequest(String operation, Map<String, String> input) {
        if (operation.isBlank()) throw new IllegalArgumentException("Missing operation name");
        return json.writeValueAsString(Map.copyOf(input));
    }

    private Map<String, String> recordOnce(UUID operationId, String operation, String request,
                                            Function<JdbcTemplate, Map<String, String>> effect) {
        return transaction.execute(tx -> {
            // The primary key makes concurrent duplicates wait for the first writer's commit or rollback.
            int inserted = jdbc.update("""
                    INSERT INTO chronos.operation_receipt(operation_id, operation, input)
                    VALUES (?, ?, ?::jsonb) ON CONFLICT (operation_id) DO NOTHING
                    """, operationId, operation, request);
            if (inserted == 0) return lookup(operationId, operation, request).orElseThrow();

            var output = Map.copyOf(effect.apply(jdbc));

            if (tx.isRollbackOnly()) throw new IllegalStateException("Step marked transaction for rollback");
            var encoded = json.writeValueAsString(output);
            if (JdbcWorkflowStore.tooLarge(encoded)) throw new IllegalArgumentException("Output exceeds 64 KiB");
            int saved = jdbc.update("""
                    UPDATE chronos.operation_receipt SET output=?::jsonb WHERE operation_id=?
                    """, encoded, operationId);
            if (saved != 1)
                throw new IllegalStateException("Missing operation receipt");

            return output;
        });
    }

    private Optional<Map<String, String>> lookup(UUID id, String operation, String request) {
        return jdbc.query("""
                SELECT operation=? AND input=?::jsonb AS matches, output
                FROM chronos.operation_receipt WHERE operation_id=?
                """, (rs, n) -> {
            if (!rs.getBoolean("matches"))
                throw new IllegalArgumentException("Conflicting operation ID");

            return Map.copyOf(json.readValue(rs.getString("output"), new TypeReference<Map<String, String>>() {}));
        }, operation, request, id).stream().findFirst();
    }

}
