package dev.chronos.boot;

import dev.chronos.core.WorkflowDefinition;
import dev.chronos.core.WorkflowRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

@AutoConfiguration
public class ChronosAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    WorkflowRegistry workflowRegistry(ObjectProvider<WorkflowDefinition> definitions) {
        return new WorkflowRegistry(definitions.stream().toList());
    }
}
