package dev.chronos.core;

import dev.chronos.api.StartRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DomainModelTest {
    private final WorkflowDefinition v2 = new WorkflowDefinition(new WorkflowKey("D", 2), List.of(
            new StepSpec.Call("A", "check", new RetryPolicy(2, Duration.ofSeconds(5))),
            new StepSpec.Wait("X", "approved", Duration.ofHours(1)),
            new StepSpec.Call("B", "finish", RetryPolicy.ONCE)));
    private final WorkflowRun run = new WorkflowRun("17", v2, 0);

    @Test
    void backoffIsBoundedAndExistingFixedDelaysStayFixed() {
        var base = Duration.ofMillis(100);
        var policy = new RetryPolicy(10, base, Duration.ofMillis(800), true);
        assertEquals(100, policy.delayMillis(1));
        for (int i = 0; i < 100; i++) {
            long second = policy.delayMillis(2);
            long capped = policy.delayMillis(Integer.MAX_VALUE);
            assertTrue(second >= 100 && second <= 200);
            assertTrue(capped >= 400 && capped <= 800);
        }
        assertEquals(100, new RetryPolicy(5, base).delayMillis(4));
        assertEquals(0, RetryPolicy.ONCE.delayMillis(1));
        assertThrows(IllegalArgumentException.class, () -> new RetryPolicy(2, base, Duration.ZERO, true));
        assertThrows(IllegalArgumentException.class, () -> new RetryPolicy(2, Duration.ZERO, base, true));
    }

    @Test
    void recoveryRequiresBothOriginalAndCurrentPermission() {
        var policy = new RetryPolicy(2, Duration.ZERO, Duration.ZERO, true);
        var definition = new WorkflowDefinition(v2.key(), List.of(new StepSpec.Call("A", "work", policy)));
        var safe = new WorkflowRun("17", definition, 0);
        assertEquals(WorkflowStatus.REVIEW, safe.leaseExpired(1, false).status());
        assertEquals(WorkflowStatus.REVIEW, run.leaseExpired(1, true).status());
        assertEquals(WorkflowStatus.ACTIVE, safe.leaseExpired(1, true).status());
        assertEquals(WorkflowStatus.REVIEW, safe.leaseExpired(2, true).status());
    }

    @Test
    void requestsPinAnExactVersion() {
        var v1 = new WorkflowDefinition("D", List.of("A", "B"));
        var registry = new WorkflowRegistry(List.of(v1, v2));
        var request = new StartRequest(v2.key(), "job-17", Map.of());
        assertSame(v1, registry.find(v1.key()).orElseThrow());
        assertSame(v2, registry.find(request.workflow()).orElseThrow());
        assertTrue(registry.find(new WorkflowKey("D", 3)).isEmpty());
    }

    @Test
    void retryChangesRevisionButKeepsTheCursorUntilSuccess() {
        var error = new StepOutcome.Failure("A", "busy", StepOutcome.Kind.TRANSIENT);
        var retry = run.apply(error, 1);
        assertEquals(WorkflowStatus.ACTIVE, retry.status());
        assertEquals(0, retry.nextIndex());
        assertEquals(1, retry.revision());
        assertTrue(retry.apply(error, 2).isFailed());
        var waiting = retry.apply(new StepOutcome.Success("A", Map.of("result", "ok")), 2);
        assertEquals(WorkflowStatus.WAITING, waiting.status());
        assertEquals(1, waiting.nextIndex());
        assertTrue(waiting.nextStep().isEmpty());
        assertThrows(IllegalStateException.class, () -> waiting.apply(new StepOutcome.Success("X")));
    }

    @Test
    void uncertainEffectsStopForReview() {
        var unknown = run.apply(new StepOutcome.Failure("A", "lost reply", StepOutcome.Kind.UNCERTAIN));
        assertEquals(WorkflowStatus.REVIEW, unknown.status());
        assertTrue(unknown.nextStep().isEmpty());
    }

    @Test
    void missingHandlerIsDetectedBeforeExecution() {
        var registry = new WorkflowRegistry(List.of(v2));
        var error = assertThrows(IllegalArgumentException.class, () -> registry.validate(v2.key(), Set.of()));
        assertEquals("Missing handler: check", error.getMessage());
    }

    @Test
    void rejectsInvalidPlansAndRequests() {
        assertThrows(IllegalArgumentException.class, () -> new WorkflowKey("D", 0));
        assertThrows(IllegalArgumentException.class, () -> new StartRequest(v2.key(), " ", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new RetryPolicy(0, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new StepSpec.Wait("X", "go", Duration.ZERO));
    }
}
