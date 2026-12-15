package com.alibaba.cloud.ai.durable;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

@AutoConfiguration
@ConditionalOnProperty(prefix = "saa.durable", name = "endpoint")
public class DurableAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "saa.durable", name = "token")
    AgentClient durableAgentClient(
            @Value("${saa.durable.endpoint}") String endpoint,
            @Value("${saa.durable.token}") String token) {
        return new AgentClient(endpoint, () -> token);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "saa.durable", name = "worker-token")
    @Lazy
    SpringAiAdapter durableSpringAiAdapter(
            ChatModel model,
            ObjectProvider<ToolCallback> callbacks,
            @Value("${saa.durable.stream:false}") boolean stream) {
        var tools =
                callbacks
                        .orderedStream()
                        .collect(
                                Collectors.toMap(
                                        t -> t.getToolDefinition().name(), Function.identity()));
        return new SpringAiAdapter(model, tools, stream);
    }

    @Bean
    @ConditionalOnProperty(prefix = "saa.durable", name = "worker-token")
    DurableLifecycle durableLifecycle(
            @Value("${saa.durable.endpoint}") String endpoint,
            @Value("${saa.durable.worker-token}") String token,
            ObjectProvider<DurableAgent<?>> agents,
            ObjectProvider<SpringAiAdapter> fallback) {
        var programs = agents.orderedStream().toList();
        return new DurableLifecycle(new AgentClient(endpoint, () -> token),
                programs.isEmpty() ? List.of(fallback.getObject()) : programs);
    }
}
