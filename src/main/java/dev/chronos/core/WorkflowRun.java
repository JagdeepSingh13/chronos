package dev.chronos.core;

import java.util.Objects;
import java.util.Optional;

/** One immutable snapshot. nextIndex counts successful steps. */
public record WorkflowRun(String id, WorkflowDefinition definition, int nextIndex,
                          Optional<String> failureReason) {

    public WorkflowRun(String id, WorkflowDefinition definition, int nextIndex) {
        this(id, definition, nextIndex, Optional.empty());
    }

    public WorkflowRun {
        if (id.isBlank()) {
            throw new IllegalArgumentException("Run ID must not be blank");
        }
        if (nextIndex < 0 || nextIndex > definition.steps().size()) {
            throw new IllegalArgumentException("Invalid next step index: " + nextIndex);
        }
        Objects.requireNonNull(failureReason, "failureReason");
        if (failureReason.isPresent()) {
            if (nextIndex == definition.steps().size()) {
                throw new IllegalArgumentException("A completed run cannot also be failed");
            }
            if (failureReason.get().isBlank()) {
                throw new IllegalArgumentException("Failure reason must not be blank");
            }
        }
    }

    public boolean isComplete() {
        return nextIndex == definition.steps().size();
    }

    public boolean isFailed() {
        return failureReason.isPresent();
    }

    public Optional<String> nextStep() {
        if (isComplete() || isFailed()) {
            return Optional.empty();
        }
        return Optional.of(definition.steps().get(nextIndex));
    }

    /** Apply one outcome to this snapshot. The caller keeps the returned snapshot. */
    public WorkflowRun apply(StepOutcome outcome) {
        String expected = nextStep().orElseThrow(
                () -> new IllegalStateException("Run " + id + " has already stopped"));

        if (!expected.equals(outcome.step())) {
            throw new IllegalArgumentException("Expected " + expected + " but received " + outcome.step());
        }

        return switch (outcome) {
            case StepOutcome.Success success -> new WorkflowRun(id, definition, nextIndex + 1);
            case StepOutcome.Failure failure ->
                    new WorkflowRun(id, definition, nextIndex, Optional.of(failure.reason()));
        };
    }
    
}
