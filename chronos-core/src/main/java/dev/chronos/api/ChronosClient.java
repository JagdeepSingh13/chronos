package dev.chronos.api;

import dev.chronos.core.WorkflowKey;
import dev.chronos.core.WorkflowStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The default JDBC store joins a writable host transaction on the same DataSource
 * for starts, delivery and cancellation. Results are provisional until commit. */
public interface ChronosClient {

    /** Join a compatible host JDBC transaction. The returned ID is provisional until commit. */
    UUID start(StartRequest request);

    /** Reuse a stable business key when the same submission may be delivered twice. */
    UUID start(Class<?> workflow, String businessKey, Object input);

    /** Each call creates a distinct run. */
    default UUID startFresh(Class<?> workflow, Object input) {
        return start(workflow, UUID.randomUUID().toString(), input);
    }

    /** A delivery ID identifies one immutable request within this run. */
    SignalDisposition deliver(UUID runId, String signal, String deliveryId, Map<String, String> payload);

    void cancel(UUID runId, String requestId);

    /** Read a successful annotated step's persisted return value, if present. */
    <T> Optional<T> output(UUID runId, String stepId, Class<T> type);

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
