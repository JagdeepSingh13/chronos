package dev.chronos.boot;

import dev.chronos.api.Activity;
import dev.chronos.api.ChronosClient;
import dev.chronos.core.WorkflowDefinition;
import dev.chronos.core.WorkflowRegistry;
import dev.chronos.engine.DefaultChronosClient;
import dev.chronos.engine.store.WorkflowStore;
import dev.chronos.jdbc.JdbcWorkflowStore;
import java.util.ArrayList;
import javax.sql.DataSource;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.context.annotation.Bean;

@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
public class ChronosAutoConfiguration {
    @Bean
    AnnotatedWorkflows annotatedWorkflows(ListableBeanFactory beans) {
        return new AnnotatedWorkflows(beans);
    }

    @Bean
    @ConditionalOnMissingBean
    WorkflowRegistry workflowRegistry(ObjectProvider<WorkflowDefinition> definitions, AnnotatedWorkflows annotated) {
        var plans = new ArrayList<>(annotated.definitions());
        definitions.forEach(plans::add);
        return new WorkflowRegistry(plans);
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
                                       ObjectProvider<Activity> activities, AnnotatedWorkflows annotated) {
        var handlers = new ArrayList<>(annotated.activities());
        activities.orderedStream().forEach(handlers::add);
        return new DefaultChronosClient(store, registry, handlers, annotated);
    }
}
