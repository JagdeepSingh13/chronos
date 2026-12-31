package dev.chronos.boot;

import java.time.Duration;
import dev.chronos.boot.worker.WorkerProperties;
import dev.chronos.api.ChronosClient;
import dev.chronos.engine.store.WorkflowStore;
import dev.chronos.jdbc.JdbcWorkflowStore;
import javax.sql.DataSource;
import static org.mockito.Mockito.mock;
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
        context.withPropertyValues("chronos.worker.lease-duration=2ms")
                .run(app -> assertThat(app.getStartupFailure()).hasRootCauseMessage(
                        "Lease duration must be at least 3 ms"));
        context.withPropertyValues("chronos.worker.lease-duration=9s").run(app ->
                assertThat(app.getBean(WorkerProperties.class).heartbeatInterval()).isEqualTo(Duration.ofSeconds(3)));
    }

    @Test
    void rejectsRemovedSettingsInsteadOfSilentlyChangingSchemaOwnership() {
        for (String setting : List.of("chronos.schema.mode=validate", "chronos.worker.migrate=false",
                "chronos.worker.heartbeat-interval=1s", "chronos.worker.shutdown-grace=5s")) {
            context.withPropertyValues(setting).run(app ->
                    assertThat(app.getStartupFailure()).hasStackTraceContaining("left unbound"));
        }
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

    @Test
    void enabledWorkerRequiresAnUnambiguousStoreAndExecutionPath() {
        var worker = context.withPropertyValues("chronos.worker.enabled=true");
        worker.run(app -> assertThat(app.getStartupFailure()).hasStackTraceContaining("requires one DefaultChronosClient"));
        worker.withBean("one", DataSource.class, () -> mock(DataSource.class))
                .withBean("two", DataSource.class, () -> mock(DataSource.class))
                .run(app -> assertThat(app.getStartupFailure()).hasStackTraceContaining("@Primary DataSource"));
        worker.withBean(ChronosClient.class, () -> mock(ChronosClient.class))
                .run(app -> assertThat(app.getStartupFailure()).hasStackTraceContaining("custom ChronosClient"));
    }

    @Test
    void customStoreAndClientSkipDefaultJdbcSetup() {
        var sources = context.withBean("one", DataSource.class, () -> mock(DataSource.class),
                        definition -> definition.setPrimary(true))
                .withBean("two", DataSource.class, () -> mock(DataSource.class));
        var store = mock(WorkflowStore.class);
        var client = mock(ChronosClient.class);
        sources.withBean(WorkflowStore.class, () -> store).withBean(ChronosClient.class, () -> client)
                .run(app -> {
                    assertThat(app).doesNotHaveBean(JdbcWorkflowStore.class);
                    assertThat(app.getBean(WorkflowStore.class)).isSameAs(store);
                    assertThat(app.getBean(ChronosClient.class)).isSameAs(client);
                });
    }
}
