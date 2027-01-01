package dev.chronos.engine.store;

import dev.chronos.api.ChronosClient.RunEvent;
import dev.chronos.api.StartRequest;
import dev.chronos.api.SignalDisposition;
import dev.chronos.api.ReviewDecision;
import dev.chronos.api.WorkflowOperator.BlockedTask;
import dev.chronos.api.ActivityContext;
import dev.chronos.core.StepOutcome;
import dev.chronos.core.WorkflowKey;
import dev.chronos.core.WorkflowRun;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Host commands may share a transaction. Reserve and finish commit independently around the handler. */
public interface WorkflowStore {

    UUID start(StartRequest request);

    SignalDisposition signal(UUID id, String signal, String deliveryId, Map<String, String> payload);
    void cancel(UUID id, String requestId);
    record ReviewTarget(BlockedTask task, String handler, boolean typed) {}
    Optional<ReviewTarget> reviewTarget(UUID id);
    void resolve(UUID id, ReviewDecision decision, BlockedTask expected);

    Optional<WorkflowRun> find(UUID id);

    Optional<Map<String, String>> output(UUID id, String stepId);

    List<RunEvent> history(UUID id, long afterSequence, int limit);

    record Invocation(String handler, ActivityContext context, long revision, long generation) {}

    Optional<Invocation> reserve(UUID id);

    /** Skip busy runs and versions this caller cannot execute. */
    Optional<Invocation> reserveNext(Set<WorkflowKey> supported);

    /** False if the claim has expired or changed hands. Never revives a lease. */
    boolean renew(Invocation invocation);

    WorkflowRun finish(Invocation invocation, StepOutcome outcome);
    
}
