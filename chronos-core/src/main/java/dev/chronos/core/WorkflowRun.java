package dev.chronos.core;

import java.util.Objects;
import java.util.Optional;

/** Immutable position. A revision counts accepted changes, including retries. */
public record WorkflowRun(String id, WorkflowDefinition definition, int nextIndex,
                          long revision, WorkflowStatus status, Optional<String> failureReason) {
    public WorkflowRun {
        Objects.requireNonNull(status);
        int size = definition.steps().size();
        if (id.isBlank() || nextIndex < 0 || nextIndex > size || revision < nextIndex) {
            throw new IllegalArgumentException("Invalid run identity, position or revision");
        }
        boolean stopped = status == WorkflowStatus.FAILED || status == WorkflowStatus.REVIEW;
        if (stopped != failureReason.isPresent() || failureReason.filter(String::isBlank).isPresent()) {
            throw new IllegalArgumentException("Only failed or uncertain runs require a reason");
        }
        if (stopped ? nextIndex == size : status != position(definition, nextIndex)) {
            throw new IllegalArgumentException("Status conflicts with position");
        }
    }

    public WorkflowRun(String id, WorkflowDefinition definition, int nextIndex) {
        this(id, definition, nextIndex, nextIndex, position(definition, nextIndex), Optional.empty());
    }

    private static WorkflowStatus position(WorkflowDefinition definition, int index) {
        if (index < 0 || index > definition.steps().size()) throw new IllegalArgumentException("Invalid index");
        if (index == definition.steps().size()) return WorkflowStatus.COMPLETED;
        return definition.steps().get(index) instanceof StepSpec.Wait
                ? WorkflowStatus.WAITING : WorkflowStatus.ACTIVE;
    }

    public boolean isComplete() { return status == WorkflowStatus.COMPLETED; }
    public boolean isFailed() { return status == WorkflowStatus.FAILED; }

    public Optional<String> nextStep() {
        return status == WorkflowStatus.ACTIVE
                ? Optional.of(definition.steps().get(nextIndex).id()) : Optional.empty();
    }

    public WorkflowRun apply(StepOutcome outcome) {
        return apply(outcome, 1);
    }

    /** Attempt is supplied by the task owner. No handler calls or scheduling happen here. */
    public WorkflowRun apply(StepOutcome outcome, int attempt) {
        String expected = nextStep().orElseThrow(() -> new IllegalStateException("Run is " + status));
        if (!expected.equals(outcome.step())) {
            throw new IllegalArgumentException("Expected " + expected + " but received " + outcome.step());
        }
        var call = (StepSpec.Call) definition.steps().get(nextIndex);
        int limit = call.retry().maxAttempts();
        if (attempt < 1 || attempt > limit) throw new IllegalArgumentException("Invalid attempt");

        if (outcome instanceof StepOutcome.Success) {
            int next = nextIndex + 1;
            return new WorkflowRun(id, definition, next, revision + 1, position(definition, next), Optional.empty());
        }
        var failure = (StepOutcome.Failure) outcome;
        if (failure.kind() == StepOutcome.Kind.TRANSIENT && attempt < limit) {
            return new WorkflowRun(id, definition, nextIndex, revision + 1, WorkflowStatus.ACTIVE, Optional.empty());
        }
        var stopped = failure.kind() == StepOutcome.Kind.UNCERTAIN ? WorkflowStatus.REVIEW : WorkflowStatus.FAILED;
        return new WorkflowRun(id, definition, nextIndex, revision + 1, stopped, Optional.of(failure.reason()));
    }
}
