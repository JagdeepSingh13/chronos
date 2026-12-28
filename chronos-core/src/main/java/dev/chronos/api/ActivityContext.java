package dev.chronos.api;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** operationId stays fixed across attempts of one task. */
public record ActivityContext(UUID runId, String stepId, UUID operationId, int attempt,
                              Map<String, String> input, Map<String, Map<String, String>> outputs) {

    public ActivityContext {
        Objects.requireNonNull(runId);
        Objects.requireNonNull(operationId);
        if (stepId.isBlank() || attempt < 1) throw new IllegalArgumentException("Invalid step or attempt");
        input = Map.copyOf(input);
        var copy = new HashMap<String, Map<String, String>>();
        outputs.forEach((step, values) -> copy.put(step, Map.copyOf(values)));
        outputs = Map.copyOf(copy);
    }
    
}
