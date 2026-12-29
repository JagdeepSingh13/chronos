package dev.chronos.core;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

public record WorkflowDefinition(
    WorkflowKey key, 
    List<StepSpec> steps
) {

    public WorkflowDefinition {
        Objects.requireNonNull(key);
        steps = List.copyOf(steps);
        if (steps.isEmpty()) throw new IllegalArgumentException("A workflow needs at least one step");

        var seen = new HashSet<String>();
        for (var step : steps) {
            if (step instanceof StepSpec.Call call && call.compensation() != null && !seen.add(call.compensation().id()))
                throw new IllegalArgumentException("Duplicate compensation ID");
            if (!seen.add(step.id())) throw new IllegalArgumentException("Duplicate step: " + step.id());
        }
    }

    /** Short form for version 1 with one same-named handler per step. */
    public WorkflowDefinition(String name, List<String> names) {
        this(
            new WorkflowKey(name, 1), 
            names.stream().<StepSpec>map(
                id -> new StepSpec.Call(id, id, RetryPolicy.ONCE)
            ).toList());
    }

}
