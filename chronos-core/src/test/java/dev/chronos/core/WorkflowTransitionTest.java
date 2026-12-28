package dev.chronos.core;

import dev.chronos.core.StepOutcome.Failure;
import dev.chronos.core.StepOutcome.Success;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowTransitionTest {
    private final WorkflowDefinition definition = new WorkflowDefinition("D", List.of("A", "B", "C"));
    private final WorkflowRun start = new WorkflowRun("17", definition, 0);

    @Test
    void successAdvancesOneStepAndPreservesThePreviousSnapshot() {
        var afterA = start.apply(new Success("A"));
        assertEquals(Optional.of("A"), start.nextStep());
        assertEquals(Optional.of("B"), afterA.nextStep());
        assertEquals(new WorkflowRun("17", definition, 1), afterA);
    }

    @Test
    void failureStopsAtTheUnfinishedStep() {
        var failed = start.apply(new Success("A")).apply(new Failure("B", "timeout"));
        assertEquals(1, failed.nextIndex());
        assertTrue(failed.isFailed());
        assertFalse(failed.isComplete());
        assertEquals(Optional.of("timeout"), failed.failureReason());
        assertTrue(failed.nextStep().isEmpty());
        assertThrows(IllegalStateException.class, () -> failed.apply(new Success("B")));
    }

    @Test
    void neitherOldNorFutureOutcomesCanAdvanceTheCurrentSnapshot() {
        var afterA = start.apply(new Success("A"));
        assertThrows(IllegalArgumentException.class, () -> afterA.apply(new Success("A")));
        assertThrows(IllegalArgumentException.class, () -> afterA.apply(new Failure("C", "timeout")));
        assertEquals(Optional.of("B"), afterA.nextStep());
    }

    @Test
    void lastSuccessClosesTheRun() {
        var done = start.apply(new Success("A")).apply(new Success("B")).apply(new Success("C"));
        assertTrue(done.isComplete());
        assertFalse(done.isFailed());
        assertTrue(done.nextStep().isEmpty());
        assertThrows(IllegalStateException.class, () -> done.apply(new Success("C")));
    }

    @Test
    void rejectsInconsistentSnapshots() {
        assertThrows(IllegalArgumentException.class, () -> new WorkflowRun("17", definition, 3, 3, WorkflowStatus.FAILED, Optional.of("error")));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowRun("17", definition, 1, 1, WorkflowStatus.FAILED, Optional.of(" ")));
        assertThrows(IllegalArgumentException.class, () -> new Failure("B", " "));
    }
}
