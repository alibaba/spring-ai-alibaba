package com.alibaba.agentrt;

import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import java.io.IOException;
import java.nio.file.Path;

@AutoConfiguration
@ConditionalOnProperty(prefix = "agentrt.agentscope", name = {"endpoint", "agent-id"})
public class ScopeAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "agentrt.agentscope", name = "token")
    DurableScopeAgent durableScopeAgent(@Value("${agentrt.agentscope.endpoint}") String endpoint,
            @Value("${agentrt.agentscope.token}") String token,
            @Value("${agentrt.agentscope.agent-id}") String id,
            @Value("${agentrt.agentscope.version:1}") String version) {
        return new DurableScopeAgent(new AgentClient(endpoint, () -> token), id, version);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "agentrt.agentscope", name = "worker-token")
    WorkerHost durableScopeWorker(@Value("${agentrt.agentscope.endpoint}") String endpoint,
            @Value("${agentrt.agentscope.worker-token}") String token,
            @Value("${agentrt.agentscope.agent-id}") String id,
            @Value("${agentrt.agentscope.version:1}") String version,
            @Value("${agentrt.agentscope.state-version:1}") String stateVersion,
            @Value("${agentrt.agentscope.workspace}") String workspace,
            Model model, ObjectProvider<Toolkit> toolkit, ObjectProvider<MiddlewareBase> hooks) throws IOException {
        var adapter = new HarnessAgentAdapter(model, Path.of(workspace).toRealPath(),
                hooks.orderedStream().toList(), toolkit.getIfAvailable());
        var binding = new FrameworkBinding(id, version, "agentscope-harness", stateVersion, adapter);
        return new WorkerHost(new AgentClient(endpoint, () -> token), binding)
                .start(binding.harness(), stateVersion);
    }
}
