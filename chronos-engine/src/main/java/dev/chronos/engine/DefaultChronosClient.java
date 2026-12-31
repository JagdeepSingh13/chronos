package dev.chronos.engine;

import dev.chronos.api.*;
import dev.chronos.core.*;
import dev.chronos.engine.store.WorkflowStore;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** One engine serves application calls, manual execution and operator review. */
public final class DefaultChronosClient implements ChronosClient, WorkflowOperator, ManualDriver {

    private final WorkflowStore store;
    private final WorkflowRegistry registry;
    private final Map<String, Activity> handlers;
    private final Set<WorkflowKey> supported;
    private final WorkflowCodec codec;

    public DefaultChronosClient(WorkflowStore store, WorkflowRegistry registry,
                                List<Activity> activities, WorkflowCodec codec) {
        this.codec = codec;
        this.store = store;
        this.registry = registry;

        var index = new HashMap<String, Activity>();
        for (var activity : activities) {
            String name = activity.name();

            if (name.isBlank() || index.putIfAbsent(name, activity) != null)
                throw new IllegalArgumentException("Invalid or duplicate handler: " + name);
        }
        handlers = Map.copyOf(index);
        supported = registry.runnableKeys(handlers.keySet());
    }

    @Override
    public UUID start(StartRequest request) {
        registry.validate(request.workflow(), handlers.keySet());
        return store.start(request);
    }

    @Override
    public UUID start(Class<?> workflow, String businessKey, Object input) {
        return start(codec.request(workflow, businessKey, input));
    }

    @Override
    public SignalDisposition deliver(UUID id, String signal, String deliveryId, Map<String, String> payload) {
        return store.signal(id, signal, deliveryId, Map.copyOf(payload));
    }

    @Override
    public void cancel(UUID id, String requestId) {
        store.cancel(id, requestId);
    }

    @Override
    public void resolve(UUID id, ReviewDecision decision) {
        var target = target(id, decision.revision());
        if (decision.result() == ReviewDecision.Result.CONFIRMED_SUCCESS) {
            var handler = handlers.get(target.handler());
            if (handler == null || target.typed() && !(handler instanceof TypedActivity))
                throw new IllegalStateException("Missing review handler");
            if (handler instanceof TypedActivity typed) typed.validateResult(decision.output());
        }
        store.resolve(id, decision, target.task());
    }

    @Override
    public Optional<BlockedTask> blocked(UUID id) {
        return store.reviewTarget(id).map(WorkflowStore.ReviewTarget::task);
    }

    @Override
    public void confirmSuccess(UUID id, long revision, String operator, String evidence, Object result) {
        var target = target(id, revision);
        if (!(handlers.get(target.handler()) instanceof TypedActivity typed))
            throw new IllegalArgumentException("Use resolve for a map activity");
        var decision = new ReviewDecision(revision, operator, evidence,
                ReviewDecision.Result.CONFIRMED_SUCCESS, typed.encodeResult(result));
        store.resolve(id, decision, target.task());
    }

    private WorkflowStore.ReviewTarget target(UUID id, long revision) {
        return store.reviewTarget(id).filter(target -> target.task().revision() == revision)
                .orElseThrow(() -> new IllegalStateException("Stale review decision"));
    }

    @Override
    public <T> Optional<T> output(UUID runId, String stepId, Class<T> type) {
        return store.output(runId, stepId).map(payload -> codec.decode(payload, type));
    }

    @Override
    public Optional<RunView> tick(UUID runId) {
        return store.reserve(runId).map(this::execute);
    }

    @Override
    public Optional<RunView> tickNext() {
        return reserveNext().map(this::execute);
    }

    Optional<WorkflowStore.Invocation> reserveNext() {
        return store.reserveNext(supported);
    }

    boolean renew(WorkflowStore.Invocation task) {
        return store.renew(task);
    }

    // Both entry points arrive here after the claim transaction commits.
    private RunView execute(WorkflowStore.Invocation task) {
        return execute(task, () -> false);
    }

    RunView execute(WorkflowStore.Invocation task, BooleanSupplier aborted) {
        if (aborted.getAsBoolean())
            throw new CancellationException();

        var outcome = invoke(handlers.get(task.handler()), task.context());
        // A handler can swallow interruption. Never start a new write after forced shutdown.
        if (aborted.getAsBoolean())
            throw new CancellationException();

        var updated = store.finish(task, outcome);
        return view(updated);
    }

    private StepOutcome invoke(Activity handler, ActivityContext context) {
        String step = context.stepId();
        if (handler == null) {
            return new StepOutcome.Failure(step, "Handler unavailable", StepOutcome.Kind.UNCERTAIN);
        }
        try {
            var result = handler.execute(context);
            if (result != null && step.equals(result.step())) return result;
        } catch (RuntimeException ex) {
            // A handler may have performed an external action before throwing.
            return new StepOutcome.Failure(step, "Handler threw an exception", StepOutcome.Kind.UNCERTAIN);
        }
        return new StepOutcome.Failure(step, "Invalid activity result", StepOutcome.Kind.UNCERTAIN);
    }

    @Override
    public Optional<RunView> inspect(UUID runId) {
        return store.find(runId).map(this::view);
    }

    private RunView view(WorkflowRun run) {
        var plan = run.definition();
        Optional<String> step = run.isComplete() || run.status() == WorkflowStatus.CANCELLED ? Optional.empty()
                : Optional.of(run.nextStep().orElseGet(() -> plan.steps().get(run.nextIndex()).id()));

        if (run.status() == WorkflowStatus.REVIEW)
            step = blocked(UUID.fromString(run.id())).filter(task -> task.revision() == run.revision())
                    .map(BlockedTask::stepId);
        return new RunView(
            UUID.fromString(run.id()), 
            plan.key(), run.status(), run.nextIndex(),
            run.revision(), step, run.failureReason()
        );
    }

    @Override
    public List<RunEvent> history(UUID id, long afterSequence, int limit) {
        return store.history(id, afterSequence, limit);
    }
}
