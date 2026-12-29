package dev.chronos.api;

import dev.chronos.core.WorkflowKey;
import dev.chronos.core.WorkflowStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Workflow operations. The optional worker also consumes tasks from this queue. */
public interface ChronosClient {

    /** Persist the run and first task. A matching duplicate request returns the same ID. */
    UUID start(StartRequest request);

    /** Reuse a stable business key when the same submission may be delivered twice. */
    UUID start(Class<?> workflow, String businessKey, Object input);

    /** Each call creates a distinct run. */
    default UUID start(Class<?> workflow, Object input) {
        return start(workflow, UUID.randomUUID().toString(), input);
    }

    /** A delivery ID identifies one immutable request within this run. */
    void signal(UUID runId, String signal, String deliveryId, Map<String, String> payload);

    void cancel(UUID runId, String requestId);

    /** Host must authorize the operator. Stale decisions are rejected. */
    void resolve(UUID runId, ReviewDecision decision);

    /** Read a successful annotated step's persisted return value, if present. */
    <T> Optional<T> output(UUID runId, String stepId, Class<T> type);

    /** Execute at most one due step. Empty when no task is ready. */
    Optional<RunView> tick(UUID runId);

    /** Execute one due step from any supported run. Empty if none can be claimed now. */
    Optional<RunView> tickNext();

    Optional<RunView> inspect(UUID runId);

    /** Pass -1 for the first page. Sequence zero is the start event. */
    List<RunEvent> history(UUID runId, long afterSequence, int limit);

    record RunView(UUID runId, WorkflowKey workflow, WorkflowStatus status, int nextIndex,
                   long revision, Optional<String> currentStep, Optional<String> failureReason) {}

    record RunEvent(long sequence, Instant occurredAt, String kind, Optional<String> stepId,
                    Map<String, String> detail) {
        public RunEvent { detail = Map.copyOf(detail); }
    }
    
}
