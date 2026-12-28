package dev.chronos.api;

import dev.chronos.core.WorkflowKey;
import java.util.Map;
import java.util.Objects;

/** Reuse the business key when resubmitting the same request. */
public record StartRequest(WorkflowKey workflow, String businessKey, Map<String, String> input) {
    public StartRequest {
        Objects.requireNonNull(workflow);
        if (businessKey.isBlank()) throw new IllegalArgumentException("Missing business key");
        input = Map.copyOf(input);
    }
}
