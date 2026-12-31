package dev.chronos.boot.workflow;

import dev.chronos.api.*;
import dev.chronos.boot.annotation.EnableChronos;
import dev.chronos.boot.annotation.FromStep;
import dev.chronos.boot.annotation.Idempotent;
import dev.chronos.boot.annotation.Retry;
import dev.chronos.boot.annotation.Step;
import dev.chronos.boot.annotation.Workflow;
import dev.chronos.core.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.*;

class WorkflowDiscoveryTest {
    @Configuration(proxyBeanMethods = false)
    @EnableChronos
    static class Host {}

    private final ApplicationContextRunner context = new ApplicationContextRunner().withUserConfiguration(Host.class);

    @Workflow(name = "text", version = 2)
    static class Text {
        @Step(order = 2)
        @Retry(maxAttempts = 3, delay = "5s", maxDelay = "20s")
        public void save(String input, @FromStep("upper") String text) {
            if (input.equals("busy")) throw new RetryableStepException("private detail");
            if (input.equals("unknown")) throw new IllegalStateException("unexpected");
        }

        @Step(order = 1, id = "upper")
        public String uppercase(String input) { return input.toUpperCase(Locale.ROOT); }
    }

    record Receipt(String orderId, int cents) {}

    @Test
    void previousJsonEnvelopeStillDecodesAndIncompatibleReviewPayloadsFail() {
        context.run(app -> {
            var codec = app.getBean(AnnotatedWorkflows.class);
            var legacy = Map.of("json", "{\"orderId\":\"O-1\",\"cents\":42}");
            assertThat(codec.decode(legacy, Receipt.class)).isEqualTo(new Receipt("O-1", 42));
            codec.validateResult(legacy, Receipt.class);
            for (String invalid : List.of("{}", "null", legacy.get("json") + " {}", "{\"orderId\":123,\"cents\":42}")) {
                assertThatThrownBy(() -> codec.validateResult(Map.of("json", invalid), Receipt.class))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        });
    }

    @Test
    void explicitImportBuildsAnOrderedVersionedPlanAlongsideManualBeans() {
        var manual = new WorkflowDefinition("manual", List.of("A"));
        context.withBean(Text.class).withBean(WorkflowDefinition.class, () -> manual).run(app -> {
            assertThat(app).hasNotFailed();
            var registry = app.getBean(WorkflowRegistry.class);
            assertThat(registry.find(manual.key())).contains(manual);
            var plan = registry.find(new WorkflowKey("text", 2)).orElseThrow();
            assertThat(plan.steps()).extracting(StepSpec::id).containsExactly("upper", "save");
            assertThat(((StepSpec.Call) plan.steps().getLast()).retry())
                    .isEqualTo(new RetryPolicy(3, Duration.ofSeconds(5), Duration.ofSeconds(20), false));
            var workflows = app.getBean(AnnotatedWorkflows.class);
            var save = workflows.activities().getLast();
            var busy = (StepOutcome.Failure) save.execute(contextFor(workflows, "busy"));
            assertThat(busy.kind()).isEqualTo(StepOutcome.Kind.TRANSIENT);
            assertThat(busy.reason()).doesNotContain("private detail");
            assertThatThrownBy(() -> save.execute(contextFor(workflows, "unknown")))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(save.execute(contextFor(workflows, "ok"))).isEqualTo(new StepOutcome.Success("save"));
        });
    }

    private ActivityContext contextFor(AnnotatedWorkflows workflows, String input) {
        return new ActivityContext(UUID.randomUUID(), "save", UUID.randomUUID(), 1,
                workflows.encode(input, String.class), Map.of("upper", workflows.encode("SAVED", String.class)));
    }

    @Test
    void rejectsADuplicateManualAndAnnotatedVersion() {
        var key = new WorkflowKey("text", 2);
        var manual = new WorkflowDefinition(key, List.of(new StepSpec.Call("a", "a", RetryPolicy.ONCE)));
        context.withBean(Text.class).withBean(WorkflowDefinition.class, () -> manual)
                .run(app -> assertThat(app.getStartupFailure()).hasRootCauseMessage("Duplicate workflow: " + key));
    }

    @Workflow(name = "bad")
    static class DuplicateOrder {
        @Step(order = 1) public void a(String input) {}
        @Step(order = 1) public void b(String input) {}
    }

    @Workflow(name = "bad")
    static class DuplicateId {
        @Step(order = 1, id = "a") public void first(String input) {}
        @Step(order = 2, id = "a") public void second(String input) {}
    }

    @Workflow(name = "bad")
    static class BadReference {
        @Step(order = 1) public void a(String input, @FromStep("later") String value) {}
    }

    @Workflow(name = "bad")
    static class BadRetry {
        @Step(order = 1) @Retry(maxAttempts = 0) public void a(String input) {}
    }

    @Workflow(name = "bad")
    static class WrongInput {
        @Step(order = 1) public void a(String input) {}
        @Step(order = 2) public void b(Integer input) {}
    }

    @Workflow(name = "bad")
    static class PrivateStep {
        @Step(order = 1) private void a(String input) {}
    }

    @Workflow(name = "bad")
    static class AsyncStep {
        @Step(order = 1) public java.util.concurrent.CompletableFuture<String> a(String input) { return null; }
    }

    @Workflow(name = "bad")
    static class MissingDatabase {
        @Step(order = 1) @Idempotent public void a(String input) {}
    }

    @Workflow(name = "bad")
    static class MissingStep {
        @Idempotent public void a(String input) {}
    }

    @Test
    void invalidWorkflowsFailAtStartupWithTheOffendingMethod() {
        rejects(MissingDatabase.class, "requires a DataSource");
        rejects(MissingStep.class, "requires @Step");
        rejects(DuplicateOrder.class, "duplicate step order");
        rejects(DuplicateId.class, "Duplicate step id");
        rejects(BadReference.class, "earlier result");
        rejects(BadRetry.class, "Invalid @Retry");
        rejects(WrongInput.class, "must take java.lang.String");
        rejects(PrivateStep.class, "public, invocable");
        rejects(AsyncStep.class, "synchronous");
    }

    private void rejects(Class<?> type, String reason) {
        context.withBean(type).run(app -> {
            assertThat(app).hasFailed();
            assertThat(app.getStartupFailure()).hasStackTraceContaining(reason)
                    .hasStackTraceContaining(type.getSimpleName());
        });
    }
}
