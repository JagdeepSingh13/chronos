package dev.chronos.engine.store;

import dev.chronos.api.ChronosClient.RunEvent;
import dev.chronos.api.StartRequest;
import dev.chronos.core.StepOutcome;
import dev.chronos.core.WorkflowRun;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

// Each write is one atomic operation. Handler code runs outside the store.
// these are implemented in JdbcWorkflowStore
public interface WorkflowStore {

    UUID start(StartRequest request);

    Optional<WorkflowRun> find(UUID id);

    List<RunEvent> history(UUID id, long afterSequence, int limit);

    WorkflowRun completeReady(UUID id, long expectedRevision, StepOutcome.Success result);

}
