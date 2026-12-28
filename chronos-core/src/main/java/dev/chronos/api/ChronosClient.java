package dev.chronos.api;

import dev.chronos.core.WorkflowKey;
import dev.chronos.core.WorkflowStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Public contract. The engine will supply the implementation. */
public interface ChronosClient {

    UUID start(StartRequest request);
    Optional<RunView> inspect(UUID runId);
    List<RunEvent> history(UUID runId, long afterSequence, int limit);
    SignalResult signal(UUID runId, Signal signal);
    CancelResult cancel(UUID runId, String requestId);

    record RunView(UUID runId, WorkflowKey workflow, WorkflowStatus status, int nextIndex,
                   long revision, Optional<String> currentStep, Optional<String> failureReason) {}

    record RunEvent(long sequence, Instant occurredAt, String kind, Optional<String> stepId) {}

    record Signal(String deliveryId, String key, Map<String, String> payload) {
        public Signal {
            if (deliveryId.isBlank() || key.isBlank()) throw new IllegalArgumentException("Missing signal identity");
            payload = Map.copyOf(payload);
        }
    }

    enum SignalResult { ACCEPTED, DUPLICATE, TOO_LATE, UNKNOWN_RUN }
    
    enum CancelResult { REQUESTED, ALREADY_REQUESTED, ALREADY_FINISHED, UNKNOWN_RUN }

}
