package com.alibaba.agentrt;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;

import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Explicit opt-in only. The adapter constructs its model client outside the BeanFactory. */
final class ManagedChatClients implements BeanPostProcessor, SmartInitializingSingleton {
    private final ConfigurableListableBeanFactory beans;
    private final ObjectProvider<AgentClient> clients;
    private final Set<String> names;
    private final String agent;
    private final String version;
    private final Duration timeout;

    ManagedChatClients(ConfigurableListableBeanFactory beans, ObjectProvider<AgentClient> clients,
            String selected, String agent, String version, Duration timeout) {
        this.beans = beans;
        this.clients = clients;
        names = names(selected);
        this.agent = agent;
        this.version = version;
        this.timeout = timeout;
        if (names.isEmpty() || agent.isBlank() || version.isBlank() || timeout.isNegative() || timeout.isZero())
            throw new IllegalArgumentException("Specify client names, agent-id, version and a positive timeout");
    }

    static Set<String> names(String list) {
        return Stream.of(list.split(",")).map(String::trim)
                .filter(name -> !name.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public void afterSingletonsInstantiated() {
        for (String name : names)
            if (!beans.containsBeanDefinition(name) || !beans.isTypeMatch(name, ChatClient.class))
                throw new IllegalArgumentException("No ChatClient bean named " + name);
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
        if (!names.contains(name)) return bean;
        if (!(bean instanceof ChatClient client))
            throw new IllegalArgumentException("Expected a ChatClient bean named " + name);
        var advisor = new DurableTurnAdvisor(clients.getObject(), timeout, agent, version);
        return client.mutate().defaultAdvisors(advisor).build();
    }
}
