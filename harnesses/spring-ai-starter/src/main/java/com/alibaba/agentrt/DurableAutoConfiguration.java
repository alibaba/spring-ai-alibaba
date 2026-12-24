package com.alibaba.agentrt;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.Function;
import java.util.stream.Collectors;

@AutoConfiguration
@ConditionalOnProperty(prefix = "agentrt.durable", name = "endpoint")
public class DurableAutoConfiguration {
    @Bean
    @ConditionalOnProperty(prefix = "agentrt.durable", name = "clients")
    static ManagedChatClients durableChatClients(
            ConfigurableListableBeanFactory beans, ObjectProvider<AgentClient> clients,
            Environment environment) {
        return new ManagedChatClients(beans, clients,
                environment.getRequiredProperty("agentrt.durable.clients"),
                environment.getRequiredProperty("agentrt.durable.agent-id"),
                environment.getProperty("agentrt.durable.version", "1"),
                Duration.ofSeconds(environment.getProperty("agentrt.durable.timeout-seconds", Long.class, 300L)));
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "agentrt.durable", name = "token")
    AgentClient durableAgentClient(
            @Value("${agentrt.durable.endpoint}") String endpoint,
            @Value("${agentrt.durable.token}") String token) {
        return new AgentClient(endpoint, () -> token);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "agentrt.durable", name = "worker-token")
    @Lazy
    SpringAiAdapter durableSpringAiAdapter(
            ObjectProvider<ChatModel> models, ConfigurableListableBeanFactory beans,
            ObjectProvider<ToolCallback> callbacks,
            @Value("${agentrt.durable.model-bean:}") String modelName,
            @Value("${agentrt.durable.tool-beans:}") String names,
            @Value("${agentrt.durable.stream:false}") boolean stream) {
        var model = modelName.isBlank() ? models.getObject() : beans.getBean(modelName, ChatModel.class);
        var selected = ManagedChatClients.names(names);
        var discovered = selected.isEmpty() ? callbacks.orderedStream()
                : selected.stream().map(beans::getBean).flatMap(bean -> Arrays.stream(
                        bean instanceof ToolCallback callback ? new ToolCallback[]{callback} : ToolCallbacks.from(bean)));
        var tools = discovered.collect(Collectors.toMap(t -> t.getToolDefinition().name(), Function.identity()));
        return new SpringAiAdapter(model, tools, stream);
    }

    @Bean
    @ConditionalOnProperty(prefix = "agentrt.durable", name = "worker-token")
    DurableLifecycle durableLifecycle(
            @Value("${agentrt.durable.endpoint}") String endpoint,
            @Value("${agentrt.durable.worker-token}") String token,
            @Value("${agentrt.durable.agent-id:}") String agentId,
            @Value("${agentrt.durable.version:1}") String version,
            @Value("${agentrt.durable.state-version:1}") String stateVersion,
            ObjectProvider<DurableAgent<?>> agents,
            ObjectProvider<SpringAiAdapter> fallback) {
        var programs = agents.orderedStream().toList();
        var worker = new AgentClient(endpoint, () -> token);
        if (!programs.isEmpty() && agentId.isBlank()) return new DurableLifecycle(worker, programs);
        var adapters = new ArrayList<HarnessAdapter>(programs);
        adapters.add(agentId.isBlank() ? fallback.getObject()
                : new FrameworkBinding(agentId, version, "spring-ai", stateVersion, fallback.getObject()));
        return new DurableLifecycle(worker, adapters);
    }
}
