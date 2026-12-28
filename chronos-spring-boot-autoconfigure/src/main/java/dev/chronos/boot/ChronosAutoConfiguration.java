package dev.chronos.boot;

import dev.chronos.api.Activity;
import dev.chronos.api.ChronosClient;
import dev.chronos.core.WorkflowDefinition;
import dev.chronos.core.WorkflowRegistry;
import dev.chronos.engine.DefaultChronosClient;
import dev.chronos.engine.store.WorkflowStore;
import dev.chronos.jdbc.JdbcWorkflowStore;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.context.annotation.Bean;

@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
public class ChronosAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    WorkflowRegistry workflowRegistry(ObjectProvider<WorkflowDefinition> definitions) {
        return new WorkflowRegistry(definitions.stream().toList());
    }

    @Bean
    @ConditionalOnSingleCandidate(DataSource.class)
    @ConditionalOnMissingBean(WorkflowStore.class)
    JdbcWorkflowStore workflowStore(DataSource source, WorkflowRegistry registry) {
        return new JdbcWorkflowStore(source, registry);
    }

    @Bean
    @ConditionalOnBean(WorkflowStore.class)
    @ConditionalOnMissingBean(ChronosClient.class)
    DefaultChronosClient chronosClient(WorkflowStore store, WorkflowRegistry registry,
                                       ObjectProvider<Activity> activities) {
        return new DefaultChronosClient(store, registry, activities.orderedStream().toList());
    }
}
