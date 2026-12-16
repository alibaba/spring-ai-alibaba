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
package io.ma.managed.server.agentservice.platform;

import io.agentscope.durable.DurableJson;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedMq;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedStores;
import io.ma.managed.server.web.auth.JwtService;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration(proxyBeanMethods = false)
@Import(VaultCrypto.class)
public class ManagedServiceConfiguration {
    @Bean(destroyMethod = "close")
    ManagedStores stores(Environment env) {
        return new ManagedStores(env);
    }

    @Bean
    ManagedProfileStore profiles(ManagedStores stores, VaultCrypto crypto) {
        return new ManagedProfileStore(stores.records(), crypto);
    }

    @Bean(destroyMethod = "close")
    ManagedMcpClients mcp() {
        return new ManagedMcpClients();
    }

    @Bean
    ManagedDefinitions definitions(Environment env, ManagedMcpClients mcp) {
        return new ManagedDefinitions(
                DurableJson.parse(env.getRequiredProperty("managed-agents.durable.model-bindings")),
                mcp);
    }

    @Bean
    PlatformDirectory directory(ManagedStores stores) {
        return new PlatformDirectory(stores.records());
    }

    @Bean(destroyMethod = "close")
    PlatformChanges platformChanges(
            ManagedMq mq, Environment env, PlatformDirectory directory, ManagedSessions sessions)
            throws Exception {
        return new PlatformChanges(
                mq, env.getRequiredProperty("managed-agents.internal-token"), directory, sessions);
    }

    @Bean
    ManagedControlPlane control(Environment env, PlatformDirectory directory) {
        return new ManagedControlPlane(
                URI.create(env.getRequiredProperty("managed-agents.control-plane-url")),
                env.getRequiredProperty("managed-agents.internal-token"),
                directory);
    }

    @Bean
    JwtService jwt(Environment env) {
        return new JwtService(env.getRequiredProperty("managed-agents.jwt.secret"));
    }

    @Bean
    RemoteSessions remoteSessions(
            ManagedStores stores,
            ManagedProfileStore profiles,
            ManagedControlPlane control,
            Environment env) {
        return new RemoteSessions(stores.records(), profiles, control, env);
    }

    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService remoteUpdates(RemoteSessions remote) {
        var executor =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            var t = new Thread(r, "remote-session-grants");
                            t.setDaemon(true);
                            return t;
                        });
        executor.scheduleWithFixedDelay(
                () -> {
                    try {
                        remote.tick();
                    } catch (RuntimeException failure) {
                        System.getLogger(getClass().getName())
                                .log(
                                        System.Logger.Level.WARNING,
                                        "Remote synchronization pending",
                                        failure);
                    }
                },
                1,
                1,
                TimeUnit.SECONDS);
        return executor;
    }

    @Bean
    ManagedSessions sessions(
            RemoteSessions remote,
            ManagedStores stores,
            ManagedProfileStore profiles,
            ManagedDefinitions definitions,
            ManagedControlPlane control,
            JwtService jwt) {
        return new ManagedSessions(
                remote,
                stores.records(),
                profiles,
                remote,
                definitions,
                control,
                jwt,
                stores.objects());
    }

    @Bean(destroyMethod = "close")
    SessionIndex sessionIndex(ManagedStores stores, ManagedMq mq, Environment env) {
        return new SessionIndex(
                stores.records(), mq, env.getRequiredProperty("managed-agents.internal-token"));
    }

    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService projectionMaintenance(ManagedSessions sessions, SessionIndex index) {
        var executor =
                Executors.newScheduledThreadPool(
                        2,
                        r -> {
                            var t = new Thread(r, "managed-projections");
                            t.setDaemon(true);
                            return t;
                        });
        schedule(executor, sessions.revisions::reconcile);
        schedule(executor, index::publish);
        return executor;
    }

    private static void schedule(ScheduledExecutorService executor, Runnable job) {
        executor.scheduleWithFixedDelay(
                () -> {
                    try {
                        job.run();
                    } catch (RuntimeException e) {
                        System.getLogger(ManagedServiceConfiguration.class.getName())
                                .log(System.Logger.Level.WARNING, "Projection retry pending", e);
                    }
                },
                0,
                1,
                TimeUnit.SECONDS);
    }

    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService platformMaintenance(ManagedSessions sessions) {
        var executor =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            var t = new Thread(r, "managed-platform-maintenance");
                            t.setDaemon(true);
                            return t;
                        });
        executor.scheduleWithFixedDelay(
                () -> {
                    try {
                        sessions.maintain();
                    } catch (RuntimeException failure) {
                        System.getLogger(ManagedServiceConfiguration.class.getName())
                                .log(
                                        System.Logger.Level.WARNING,
                                        "Platform maintenance pending",
                                        failure);
                    }
                },
                0,
                1,
                TimeUnit.SECONDS);
        return executor;
    }

    @Bean
    ManagedMq platformMq(Environment env) {
        return ManagedMq.from(env);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    DurablePlatformServer durableServer(
            RemoteSessions remote,
            ManagedProfileStore profiles,
            ManagedControlPlane control,
            ManagedSessions sessions,
            Environment env)
            throws Exception {
        return new DurablePlatformServer(
                        new InetSocketAddress(
                                env.getProperty("managed-agents.durable.internal-host", "0.0.0.0"),
                                env.getProperty(
                                        "managed-agents.durable.internal-port",
                                        Integer.class,
                                        9084)),
                        profiles,
                        remote,
                        control,
                        sessions::freshPolicy,
                        env.getRequiredProperty("managed-agents.durable.hands-token"),
                        env.getProperty(
                                "managed-agents.durable.service-parallelism", Integer.class, 0))
                .withTeam(sessions.team);
    }

    @Bean
    SecurityWebFilterChain serviceSecurity(ServerHttpSecurity http) {
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .authorizeExchange(
                        e ->
                                e.pathMatchers(
                                                "/v1/sessions",
                                                "/internal/platform/sessions/**",
                                                "/internal/platform/revisions/notify",
                                                "/v1/sessions/**",
                                                "/actuator/health",
                                                "/actuator/health/**")
                                        .permitAll()
                                        .anyExchange()
                                        .denyAll())
                .build();
    }
}
