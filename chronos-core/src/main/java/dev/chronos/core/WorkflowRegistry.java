package dev.chronos.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A read-only index of definitions, shared by runs in one application. */
public final class WorkflowRegistry {
    private final Map<String, WorkflowDefinition> definitions;

    public WorkflowRegistry(List<WorkflowDefinition> workflows) {
        var index = new HashMap<String, WorkflowDefinition>();
        for (var workflow : workflows) {
            if (index.putIfAbsent(workflow.name(), workflow) != null) {
                throw new IllegalArgumentException("Duplicate workflow name: " + workflow.name());
            }
        }
        definitions = Map.copyOf(index);
    }

    public Optional<WorkflowDefinition> find(String name) {
        return Optional.ofNullable(definitions.get(name));
    }
}
