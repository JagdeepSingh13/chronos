package dev.chronos.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowRunTest {
    private final WorkflowDefinition definition =
            new WorkflowDefinition("D", List.of("A", "B", "C"));

    @Test
    void runsShareStepsButHaveIndependentPositions() {
        var first = new WorkflowRun("17", definition, 0);
        var second = new WorkflowRun("18", definition, 2);
        var finished = new WorkflowRun("19", definition, 3);

        assertEquals(Optional.of("A"), first.nextStep());
        assertEquals(Optional.of("C"), second.nextStep());
        assertFalse(second.isComplete());
        assertTrue(finished.isComplete());
        assertEquals(Optional.empty(), finished.nextStep());
    }

    @Test
    void neitherCallerNorReaderCanChangeSteps() {
        var original = new ArrayList<>(List.of("A"));
        var plan = new WorkflowDefinition("D", original);
        original.clear();
        assertEquals("A", plan.steps().getFirst().id());
        assertThrows(UnsupportedOperationException.class, () -> plan.steps().clear());
    }

    @Test
    void rejectsInvalidDefinitions() {
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition(" ", List.of("A")));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("D", List.of()));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("D", List.of(" ")));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowDefinition("D", List.of("A", "A")));
    }

    @Test
    void rejectsInvalidRunSnapshots() {
        assertThrows(IllegalArgumentException.class, () -> new WorkflowRun(" ", definition, 0));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowRun("17", definition, -1));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowRun("17", definition, 4));
    }
}
