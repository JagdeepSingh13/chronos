package dev.chronos.core;

import java.util.HashSet;
import java.util.List;

/** The ordered steps shared by all runs of this workflow. */
public record WorkflowDefinition(String name, List<String> steps) {
    public WorkflowDefinition {
        if (name.isBlank()) {
            throw new IllegalArgumentException("Workflow name must not be blank");
        }

        steps = List.copyOf(steps);
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("A workflow needs at least one step");
        }

        var seen = new HashSet<String>();
        for (String step : steps) {
            if (step.isBlank()) {
                throw new IllegalArgumentException("Step names must not be blank");
            }
            if (!seen.add(step)) {
                throw new IllegalArgumentException("Duplicate step: " + step);
            }
        }
    }
}
