package dev.chronos.api;

import java.util.Optional;
import java.util.UUID;

/** The host authorizes the operator and verifies external evidence. JDBC decisions join the host write. */
public interface WorkflowOperator {
    enum Direction { FORWARD, COMPENSATE }
    record BlockedTask(UUID operationId, String stepId, Direction direction, long revision,
                       Optional<String> originalFailure) {}

    Optional<BlockedTask> blocked(UUID runId);
    void resolve(UUID runId, ReviewDecision decision);

    /** Pass the original Java result, or null for a void step. */
    void confirmSuccess(UUID runId, long revision, String operator, String evidence, Object result);
}
