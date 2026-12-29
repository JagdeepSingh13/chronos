package dev.chronos.boot;

import dev.chronos.core.WorkflowDefinition;
import dev.chronos.core.WorkflowRegistry;
import dev.chronos.core.WorkflowKey;
import dev.chronos.core.WorkflowRun;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class ChronosAutoConfigurationTest {
    // Let Boot discover the library through its imports file, as a host would.
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {}

    private final ApplicationContextRunner context =
            new ApplicationContextRunner().withUserConfiguration(Host.class);

    @Test
    void discoversDefinitionsByWorkflowNameAndKeepsRunProgressSeparate() {
        var plan = new WorkflowDefinition("D", List.of("A", "B", "C"));
        context.withBean("first", WorkflowDefinition.class, () -> plan)
                .withBean("second", WorkflowDefinition.class,
                        () -> new WorkflowDefinition("E", List.of("X")))
                .run(app -> {
                    assertThat(app).hasSingleBean(WorkflowRegistry.class);
                    var registry = app.getBean(WorkflowRegistry.class);
                    var shared = registry.find(new WorkflowKey("D", 1)).orElseThrow();
                    assertThat(shared).isSameAs(plan);
                    assertThat(registry.find(new WorkflowKey("E", 1))).isPresent();
                    assertThat(new WorkflowRun("17", shared, 0).nextStep()).contains("A");
                    assertThat(new WorkflowRun("18", shared, 2).nextStep()).contains("C");
                });
    }

    @Test
    void validatesWorkerSettingsBeforeStartingThreads() {
        context.withPropertyValues("chronos.worker.concurrency=0").run(app ->
                assertThat(app.getStartupFailure()).hasRootCauseMessage("Worker concurrency must be positive"));
        context.withPropertyValues("chronos.worker.lease-duration=5s", "chronos.worker.heartbeat-interval=4s")
                .run(app -> assertThat(app.getStartupFailure()).hasRootCauseMessage(
                        "Heartbeat must be at least 1 ms and at most half the lease duration"));
    }

    @Test
    void allowsAnEmptyRegistry() {
        context.run(app -> assertThat(app.getBean(WorkflowRegistry.class).find(new WorkflowKey("D", 1))).isEmpty());
    }

    @Test
    void rejectsAmbiguousNamesAtStartup() {
        context.withBean("one", WorkflowDefinition.class, () -> new WorkflowDefinition("D", List.of("A")))
                .withBean("two", WorkflowDefinition.class, () -> new WorkflowDefinition("D", List.of("B")))
                .run(app -> assertThat(app.getStartupFailure()).hasRootCauseMessage("Duplicate workflow: WorkflowKey[name=D, version=1]"));
    }

    @Test
    void respectsARegistrySuppliedByTheHost() {
        var custom = new WorkflowRegistry(List.of());
        context.withBean(WorkflowRegistry.class, () -> custom).run(app -> {
            assertThat(app).hasSingleBean(WorkflowRegistry.class);
            assertThat(app.getBean(WorkflowRegistry.class)).isSameAs(custom);
        });
    }
}
