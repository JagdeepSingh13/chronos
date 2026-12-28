package dev.chronos.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class WorkflowRegistry {
    private final Map<WorkflowKey, WorkflowDefinition> definitions;

    public WorkflowRegistry(List<WorkflowDefinition> workflows) {
        var index = new HashMap<WorkflowKey, WorkflowDefinition>();
        for (var workflow : workflows) {
            if (index.putIfAbsent(workflow.key(), workflow) != null) {
                throw new IllegalArgumentException("Duplicate workflow: " + workflow.key());
            }
        }
        definitions = Map.copyOf(index);
    }

    public Optional<WorkflowDefinition> find(WorkflowKey key) {
        return Optional.ofNullable(definitions.get(key));
    }

    /** Validate references against the names already indexed by the client. */
    public void validate(WorkflowKey key, Set<String> handlers) {
        var plan = find(key).orElseThrow(() -> new IllegalArgumentException("Unknown workflow: " + key));
        for (var step : plan.steps()) {
            if (step instanceof StepSpec.Call call && !handlers.contains(call.handler())) {
                throw new IllegalArgumentException("Missing handler: " + call.handler());
            }
        }
    }
}
