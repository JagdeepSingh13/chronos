package dev.chronos.engine;

import dev.chronos.api.*;
import dev.chronos.core.*;
import dev.chronos.engine.store.WorkflowStore;
import java.util.*;

/** A tick runs one activity on the caller's thread. */
public final class DefaultChronosClient implements ChronosClient {
    private final WorkflowStore store;
    private final WorkflowRegistry registry;
    private final Map<String, Activity> handlers;

    public DefaultChronosClient(WorkflowStore store, WorkflowRegistry registry, List<Activity> activities) {
        this.store = store;
        this.registry = registry;
        var index = new HashMap<String, Activity>();
        for (var activity : activities) {
            String name = activity.name();
            if (name.isBlank() || index.putIfAbsent(name, activity) != null) {
                throw new IllegalArgumentException("Invalid or duplicate handler: " + name);
            }
        }
        handlers = Map.copyOf(index);
    }

    @Override
    public UUID start(StartRequest request) {
        registry.validate(request.workflow(), handlers.keySet());
        return store.start(request);
    }

    @Override
    public Optional<RunView> tick(UUID runId) {
        var reserved = store.reserve(runId);
        if (reserved.isEmpty()) return Optional.empty();

        // The claim committed. No database transaction spans the host's code.
        var task = reserved.get();
        var outcome = invoke(handlers.get(task.handler()), task.context());
        var updated = store.finish(task, outcome);
        return Optional.of(view(updated));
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
        Optional<String> step = run.isComplete() ? Optional.empty()
                : Optional.of(plan.steps().get(run.nextIndex()).id());
        return new RunView(UUID.fromString(run.id()), plan.key(), run.status(), run.nextIndex(),
                run.revision(), step, run.failureReason());
    }

    @Override
    public List<RunEvent> history(UUID id, long afterSequence, int limit) {
        return store.history(id, afterSequence, limit);
    }
}
