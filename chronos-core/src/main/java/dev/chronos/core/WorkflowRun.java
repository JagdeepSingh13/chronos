package dev.chronos.core;

import java.util.Objects;
import java.util.Optional;

/** Immutable position. A revision counts accepted changes, including retries. */
public record WorkflowRun(String id, WorkflowDefinition definition, int nextIndex,
                          long revision, WorkflowStatus status, Optional<String> failureReason,
                          WorkflowStatus terminalTarget) {
    public WorkflowRun(String id, WorkflowDefinition definition, int nextIndex, long revision,
                       WorkflowStatus status, Optional<String> reason) {
        this(id, definition, nextIndex, revision, status, reason, null);
    }

    public WorkflowRun {
        Objects.requireNonNull(status);
        int size = definition.steps().size();
        if (id.isBlank() || nextIndex < 0 || nextIndex > size || revision < nextIndex) {
            throw new IllegalArgumentException("Invalid run identity, position or revision");
        }
        boolean stopped = status == WorkflowStatus.FAILED || status == WorkflowStatus.REVIEW;
        boolean failing = status == WorkflowStatus.COMPENSATING && terminalTarget == WorkflowStatus.FAILED;
        if ((stopped || failing) != failureReason.isPresent()) {
            throw new IllegalArgumentException("Only failed or uncertain runs require a reason");
        }
        if (failureReason.isPresent() && failureReason.get().isBlank()) {
            throw new IllegalArgumentException("Failure reason must not be blank");
        }
        if (terminalTarget != null && terminalTarget != WorkflowStatus.FAILED && terminalTarget != WorkflowStatus.CANCELLED)
            throw new IllegalArgumentException("Invalid cleanup target");

        var step = nextIndex == size ? null : definition.steps().get(nextIndex);
        switch (status) {
            case ACTIVE, WAITING, COMPLETED -> {
                if (status != position(definition, nextIndex))
                    throw new IllegalArgumentException("Status conflicts with position");
            }
            case FAILED, REVIEW -> {
                if (step == null) throw new IllegalArgumentException("A completed run cannot fail");
            }
            case COMPENSATING -> {
                if (terminalTarget == null || !(step instanceof StepSpec.Call call) || call.compensation() == null)
                    throw new IllegalArgumentException("Missing compensation or target");
            }
            case CANCELLING -> {
                if (terminalTarget != WorkflowStatus.CANCELLED || !(step instanceof StepSpec.Call))
                    throw new IllegalArgumentException("Missing in-flight call");
            }
            case CANCELLED -> { /* Cancellation can stop at any position. */ }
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
        if (status == WorkflowStatus.COMPENSATING)
            return Optional.of(((StepSpec.Call) definition.steps().get(nextIndex)).compensation());
        if (status != WorkflowStatus.ACTIVE && status != WorkflowStatus.CANCELLING) return Optional.empty();
        return Optional.of((StepSpec.Call) definition.steps().get(nextIndex));
    }

    public Optional<String> nextStep() {
        return currentCall().map(StepSpec.Call::id);
    }

    private WorkflowRun move(int index, WorkflowStatus state, String reason, WorkflowStatus target) {
        return new WorkflowRun(id, definition, index, revision + 1, state, Optional.ofNullable(reason), target);
    }

    private WorkflowRun advance() {
        return move(nextIndex + 1, position(definition, nextIndex + 1), null, null);
    }

    public WorkflowRun resume(boolean timedOut) {
        if (status != WorkflowStatus.WAITING) throw new IllegalStateException("No open wait");
        var wait = (StepSpec.Wait) definition.steps().get(nextIndex);
        if (timedOut && wait.failOnTimeout()) return cleanup(nextIndex - 1, WorkflowStatus.FAILED, "Signal timed out");
        return advance();
    }

    public enum PendingWork { NONE, LEASED, UNCONFIRMED }

    public WorkflowRun cancel(PendingWork pending) {
        if (status != WorkflowStatus.ACTIVE && status != WorkflowStatus.WAITING)
            throw new IllegalStateException("Cannot cancel " + status);
        if (pending == PendingWork.UNCONFIRMED)
            return move(nextIndex, WorkflowStatus.REVIEW, "Cancelled with unconfirmed earlier attempt", WorkflowStatus.CANCELLED);
        if (pending == PendingWork.LEASED) return move(nextIndex, WorkflowStatus.CANCELLING, null, WorkflowStatus.CANCELLED);
        return cleanup(nextIndex - 1, WorkflowStatus.CANCELLED, null);
    }

    // During cleanup the cursor points to the forward step being undone.
    private WorkflowRun cleanup(int from, WorkflowStatus target, String reason) {
        for (int i = from; i >= 0; i--) {
            if (definition.steps().get(i) instanceof StepSpec.Call call && call.compensation() != null)
                return move(i, WorkflowStatus.COMPENSATING, target == WorkflowStatus.FAILED
                        ? Objects.requireNonNullElse(reason, "Confirmed corrective action") : null, target);
        }
        return move(nextIndex, target, target == WorkflowStatus.FAILED
                ? Objects.requireNonNullElse(reason, "Failure cleanup completed") : null, null);
    }

    public WorkflowRun resolve(boolean effectConfirmed, boolean corrective, String originalFailure) {
        if (status != WorkflowStatus.REVIEW) throw new IllegalStateException("Not in review");
        if (corrective && !effectConfirmed) throw new IllegalArgumentException("Confirm cleanup before proceeding");
        if (terminalTarget != null) {
            // A successful forward call needs undo. A completed correction is already undone.
            int from = effectConfirmed && !corrective ? nextIndex : nextIndex - 1;
            return cleanup(from, terminalTarget, originalFailure);
        }
        return effectConfirmed ? advance() : cleanup(nextIndex - 1, WorkflowStatus.FAILED, "Confirmed no effect");
    }

    /** An expired lease proves only that the worker lost permission to finish. */
    public WorkflowRun leaseExpired(int attempt, boolean originallyIdempotent) {
        var policy = currentCall().orElseThrow().retry();
        if (attempt < 1) throw new IllegalArgumentException("Missing attempt");
        if (status != WorkflowStatus.CANCELLING && originallyIdempotent && policy.idempotent() && attempt < policy.maxAttempts()) {
            return move(nextIndex, status, failureReason.orElse(null), terminalTarget);
        }
        if (status == WorkflowStatus.CANCELLING)
            return move(nextIndex, WorkflowStatus.REVIEW, "In-flight lease expired during cancellation", terminalTarget);
        String reason = attempt >= policy.maxAttempts() ? "Lease expired, attempts exhausted"
                : "Lease expired, outcome unknown and replay unsafe";
        return move(nextIndex, WorkflowStatus.REVIEW, reason, terminalTarget);
    }

    public WorkflowRun apply(StepOutcome outcome) {
        return apply(outcome, 1);
    }

    /** Attempt is supplied by the task owner. No handler calls or scheduling happen here. */
    public WorkflowRun apply(StepOutcome outcome, int attempt) {
        return apply(outcome, attempt, false);
    }

    public WorkflowRun apply(StepOutcome outcome, int attempt, boolean earlierEffectUnknown) {
        var call = currentCall().orElseThrow(() -> new IllegalStateException("Run is " + status));
        if (!call.id().equals(outcome.step())) {
            throw new IllegalArgumentException("Expected " + call.id() + " but received " + outcome.step());
        }
        int limit = call.retry().maxAttempts();
        if (attempt < 1 || attempt > limit) throw new IllegalArgumentException("Invalid attempt");

        if (outcome instanceof StepOutcome.Success) {
            if (status == WorkflowStatus.CANCELLING) return cleanup(nextIndex, terminalTarget, null);
            if (status == WorkflowStatus.COMPENSATING) return cleanup(nextIndex - 1, terminalTarget, failureReason.orElse(null));
            return advance();
        }
        var failure = (StepOutcome.Failure) outcome;
        boolean lostReply = failure.kind() == StepOutcome.Kind.RETRYABLE_UNKNOWN;
        boolean retryable = failure.kind() == StepOutcome.Kind.TRANSIENT || (lostReply && call.retry().idempotent());
        if (retryable && attempt < limit && status != WorkflowStatus.CANCELLING)
            return move(nextIndex, status, failureReason.orElse(null), terminalTarget);
        if (earlierEffectUnknown || lostReply)
            return move(nextIndex, WorkflowStatus.REVIEW, "Unconfirmed effect after attempt " + attempt, terminalTarget);
        if (failure.kind() == StepOutcome.Kind.UNCERTAIN || status == WorkflowStatus.COMPENSATING
                || (status == WorkflowStatus.CANCELLING && failure.kind() == StepOutcome.Kind.TRANSIENT))
            return move(nextIndex, WorkflowStatus.REVIEW, failure.reason(), terminalTarget);
        return cleanup(nextIndex - 1, status == WorkflowStatus.CANCELLING
                ? WorkflowStatus.CANCELLED : WorkflowStatus.FAILED, failure.reason());
    }
}
