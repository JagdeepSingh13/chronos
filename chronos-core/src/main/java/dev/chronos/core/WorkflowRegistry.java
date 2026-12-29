package dev.chronos.core;

import java.util.HashMap;
import java.util.HashSet;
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
        missingHandler(plan, handlers).ifPresent(name -> {
            throw new IllegalArgumentException("Missing handler: " + name);
        });
    }

    /** A worker may share the queue with deployments running other plan versions. */
    public Set<WorkflowKey> runnableKeys(Set<String> handlers) {
        var keys = new HashSet<WorkflowKey>();
        for (var plan : definitions.values()) {
            if (missingHandler(plan, handlers).isEmpty()) keys.add(plan.key());
        }
        return Set.copyOf(keys);
    }

    private Optional<String> missingHandler(WorkflowDefinition plan, Set<String> handlers) {
        for (var step : plan.steps()) {
            if (step instanceof StepSpec.Call call) {
                if (!handlers.contains(call.handler())) return Optional.of(call.handler());
                var undo = call.compensation();
                if (undo != null && !handlers.contains(undo.handler())) return Optional.of(undo.handler());
            }
        }
        return Optional.empty();
    }
}
