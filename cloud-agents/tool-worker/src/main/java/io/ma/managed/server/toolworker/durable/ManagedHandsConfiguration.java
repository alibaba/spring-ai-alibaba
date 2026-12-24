/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.ma.managed.server.toolworker.durable;

import io.ma.managed.server.durable.ManagedLiveEvents;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedMq;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import io.ma.managed.server.durable.ManagedStores;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration(proxyBeanMethods = false)
@Import(VaultCrypto.class)
public class ManagedHandsConfiguration {
    @Bean(destroyMethod = "close")
    ManagedStores handsStores(Environment env) {
        return new ManagedStores(env);
    }

    @Bean
    ManagedRuntimeClient handsPlatform(Environment env) {
        return new ManagedRuntimeClient(
                URI.create(env.getRequiredProperty("managed-agents.durable.service-url")),
                env.getRequiredProperty("managed-agents.durable.hands-token"));
    }

    @Bean(destroyMethod = "close")
    ManagedMcpClients mcpClients() {
        return new ManagedMcpClients();
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    ManagedSandboxes sandboxes(
            ManagedStores stores,
            VaultCrypto crypto,
            ManagedRuntimeClient platform,
            Environment env) {
        return new ManagedSandboxes(
                stores.records(),
                crypto,
                platform,
                Path.of(
                        env.getProperty(
                                "managed-agents.durable.local-sandboxes", "./data/sandboxes")),
                env.getProperty(
                        "managed-agents.durable.local-sandbox-enabled", Boolean.class, false));
    }

    @Bean(destroyMethod = "close")
    ManagedHandsExecutors hands(
            ManagedStores stores,
            ManagedRuntimeClient platform,
            ManagedSandboxes sandboxes,
            ManagedMcpClients mcp,
            ManagedLiveEvents liveEvents,
            Environment env) {
        return new ManagedHandsExecutors(
                stores.records(),
                platform,
                sandboxes::executor,
                mcp,
                liveEvents.transport(),
                env.getProperty("managed-agents.durable.hands-parallelism", Integer.class, 0),
                env.getProperty(
                        "managed-agents.durable.hands-recovery-parallelism", Integer.class, 0),
                env.getProperty("managed-agents.durable.hands-batch-parallelism", Integer.class, 0),
                error ->
                        System.getLogger(ManagedHandsConfiguration.class.getName())
                                .log(
                                        System.Logger.Level.WARNING,
                                        "Hands execution pending",
                                        error));
    }

    @Bean(destroyMethod = "close")
    ManagedLiveEvents handsLiveEvents(Environment env) {
        return ManagedLiveEvents.handsPublisher(env);
    }

    @Bean
    RuntimeHands runtimeHands(
            ManagedStores stores,
            ManagedRuntimeClient platform,
            ManagedHandsExecutors hands,
            Environment env) {
        String token = env.getProperty("MANAGED_AGENTS_RUNTIME_HANDS_TOKEN", "");
        if (token.isBlank()) throw new IllegalArgumentException("Runtime Hands token is required");
        return new RuntimeHands(
                env.getRequiredProperty("MANAGED_AGENTS_RUNTIME_URL"),
                token,
                stores.records(),
                platform,
                hands,
                "rocketmq".equals(env.getProperty("AGENTRT_DISPATCH")) ? ManagedMq.from(env) : null,
                env.getProperty("MANAGED_AGENTS_RUNTIME_HANDS", "managed-tools"));
    }

    @Bean
    ManagedHandsLifecycle handsLifecycle(
            RuntimeHands worker, ManagedHandsExecutors hands, Environment env) {
        return new ManagedHandsLifecycle(
                worker,
                hands,
                env.getProperty(
                        "managed-agents.durable.hands-drain-timeout",
                        Duration.class,
                        Duration.ofSeconds(20)));
    }

    @Bean
    HealthIndicator handsHealth(RuntimeHands worker) {
        return () -> {
            return worker.isRunning() ? Health.up().build() : Health.outOfService().build();
        };
    }

    @Bean
    SecurityWebFilterChain handsSecurity(ServerHttpSecurity http) {
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .authorizeExchange(
                        e ->
                                e.pathMatchers("/actuator/health", "/actuator/health/**")
                                        .permitAll()
                                        .anyExchange()
                                        .denyAll())
                .build();
    }
}
