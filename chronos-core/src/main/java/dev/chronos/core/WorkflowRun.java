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
        if (stopped != failureReason.isPresent()) {
            throw new IllegalArgumentException("Only failed or uncertain runs require a reason");
        }
        if (failureReason.isPresent() && failureReason.get().isBlank()) {
            throw new IllegalArgumentException("Failure reason must not be blank");
        }
        if (stopped && nextIndex == size) throw new IllegalArgumentException("A completed run cannot fail");
        if (!stopped && status != position(definition, nextIndex)) {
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

    public Optional<StepSpec.Call> currentCall() {
        if (status != WorkflowStatus.ACTIVE) return Optional.empty();
        return Optional.of((StepSpec.Call) definition.steps().get(nextIndex));
    }

    public Optional<String> nextStep() {
        return currentCall().map(StepSpec.Call::id);
    }

    /** An expired lease proves only that the worker lost permission to finish. */
    public WorkflowRun leaseExpired(int attempt, boolean originallyIdempotent) {
        var policy = currentCall().orElseThrow().retry();
        if (attempt < 1) throw new IllegalArgumentException("Missing attempt");
        if (originallyIdempotent && policy.idempotent() && attempt < policy.maxAttempts()) {
            return new WorkflowRun(id, definition, nextIndex, revision + 1, WorkflowStatus.ACTIVE, Optional.empty());
        }
        String reason = attempt >= policy.maxAttempts() ? "Lease expired, attempts exhausted"
                : "Lease expired, outcome unknown and replay unsafe";
        return new WorkflowRun(id, definition, nextIndex, revision + 1, WorkflowStatus.REVIEW, Optional.of(reason));
    }

    public WorkflowRun apply(StepOutcome outcome) {
        return apply(outcome, 1);
    }

    /** Attempt is supplied by the task owner. No handler calls or scheduling happen here. */
    public WorkflowRun apply(StepOutcome outcome, int attempt) {
        var call = currentCall().orElseThrow(() -> new IllegalStateException("Run is " + status));
        if (!call.id().equals(outcome.step())) {
            throw new IllegalArgumentException("Expected " + call.id() + " but received " + outcome.step());
        }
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
