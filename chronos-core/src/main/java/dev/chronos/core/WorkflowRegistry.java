package dev.chronos.core;

import dev.chronos.api.Activity;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    /** Validate the complete plan before accepting work. No activity is invoked. */
    public WorkflowDefinition resolve(WorkflowKey key, Collection<Activity> handlers) {
        var plan = find(key).orElseThrow(() -> new IllegalArgumentException("Unknown workflow: " + key));
        var names = new java.util.HashSet<String>();
        for (var activity : handlers) {
            String name = activity.name();
            if (name.isBlank() || !names.add(name)) {
                throw new IllegalArgumentException("Invalid or duplicate handler: " + name);
            }
        }
        for (var step : plan.steps()) {
            if (step instanceof StepSpec.Call call && !names.contains(call.handler())) {
                throw new IllegalArgumentException("Missing handler: " + call.handler());
            }
        }
        return plan;
    }
}
