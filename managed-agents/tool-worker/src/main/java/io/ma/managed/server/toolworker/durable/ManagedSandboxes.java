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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.Executor;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.sandbox.LocalSandboxClient;
import io.agentscope.extensions.durable.sandbox.SandboxBindings;
import io.agentscope.extensions.sandbox.e2b.E2bSandboxApiException;
import io.agentscope.extensions.sandbox.e2b.E2bSandboxClient;
import io.agentscope.extensions.sandbox.e2b.E2bSandboxClientOptions;
import io.agentscope.extensions.sandbox.e2b.E2bSandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.FileEntry;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Platform environment and ownership policy; Durable owns the physical resource lifecycle. */
public final class ManagedSandboxes implements AutoCloseable {
    private final RecordStore records;
    private final ManagedRuntimeClient platform;
    private final LocalSandboxClient local;
    private final SandboxBindings bindings;
    private final ScheduledExecutorService maintenance =
            Executors.newSingleThreadScheduledExecutor(
                    action -> {
                        var thread = new Thread(action, "managed-sandbox-policy");
                        thread.setDaemon(true);
                        return thread;
                    });

    public ManagedSandboxes(
            RecordStore records,
            VaultCrypto crypto,
            ManagedRuntimeClient platform,
            Path localRoot,
            boolean localEnabled) {
        this.records = records;
        this.platform = platform;
        local = localEnabled ? new LocalSandboxClient(localRoot) : null;
        bindings =
                SandboxBindings.builder()
                        .stateStore(records)
                        .resolver(this::target)
                        .protect(crypto::encrypt, crypto::decrypt)
                        .canDelete(binding -> mayDelete(session(binding)))
                        .build();
    }

    public Executor executor(ManagedProfile profile, ToolBinding tool) {
        return bindings.executor(binding(profile), tool);
    }

    SandboxBindings.Binding binding(ManagedProfile profile) {
        SessionKey owner = profile.session().key();
        for (int depth = 0; depth <= 8; depth++) {
            var alias =
                    records.snapshot(owner.storageKey(), tx -> tx.get("platform:sandbox-owner"));
            if (alias == null) {
                // Shared children use their owner's frozen environment and definition files.
                var root =
                        owner.equals(profile.session().key()) ? profile : platform.profile(owner);
                return new SandboxBindings.Binding(
                        owner.namespace(),
                        owner.sessionId(),
                        root.binding().definitionVersion(),
                        DurableJson.value(Map.of("session", owner)));
            }
            var parent = DurableJson.convert(alias, SessionKey.class);
            if (!owner.namespace().equals(parent.namespace()))
                throw new SecurityException("Shared workspace scope differs");
            owner = parent;
        }
        throw new SecurityException("Shared workspace chain is cyclic or too deep");
    }

    private static SessionKey session(SandboxBindings.Binding binding) {
        var session =
                DurableJson.convert(binding.configuration().required("session"), SessionKey.class);
        if (!session.namespace().equals(binding.namespace())
                || !session.sessionId().equals(binding.id()))
            throw new SecurityException("Sandbox owner identity differs");
        return session;
    }

    private SandboxBindings.Target target(SandboxBindings.Binding binding) {
        var profile = platform.profile(session(binding));
        if (!profile.binding().definitionVersion().equals(binding.version()))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Sandbox definition differs");
        var environment = profile.resolved().required("environment");
        var workspace = new WorkspaceSpec();
        profile.resolved()
                .path("definitionFiles")
                .fields()
                .forEachRemaining(
                        entry -> {
                            var path = Path.of(entry.getKey()).normalize();
                            if (path.isAbsolute()
                                    || path.toString().isBlank()
                                    || path.startsWith("..")
                                    || path.startsWith(".durable-executions")
                                    || path.startsWith(".durable-sandbox-identity"))
                                throw new IllegalArgumentException("Invalid definition path");
                            workspace
                                    .getEntries()
                                    .put(path.toString(), new FileEntry(entry.getValue().asText()));
                        });
        if ("local".equals(environment.path("type").asText())) {
            if (local == null)
                throw new SecurityException(
                        "Local Sandbox requires explicit development configuration");
            return local.target(workspace);
        }
        var options = cloudOptions(environment);
        workspace.setRoot(options.getWorkspaceRoot());
        var client = new E2bSandboxClient(options, null);
        return SandboxBindings.Target.using(
                        client,
                        workspace,
                        null,
                        sandbox -> ((E2bSandboxState) sandbox.getState()).getSandboxId())
                .withDestroy(
                        sandbox -> {
                            try {
                                sandbox.shutdown();
                            } catch (E2bSandboxApiException missing) {
                                if (missing.getStatus() != 404) throw missing;
                            }
                        });
    }

    public void start() {
        maintenance.scheduleWithFixedDelay(
                () -> {
                    try {
                        tick();
                    } catch (RuntimeException failure) {
                        System.getLogger(ManagedSandboxes.class.getName())
                                .log(
                                        System.Logger.Level.WARNING,
                                        "Sandbox maintenance pending",
                                        failure);
                    }
                },
                0,
                1,
                TimeUnit.SECONDS);
    }

    void tick() {
        cleanupPending();
        bindings.tick();
    }

    private boolean mayDelete(SessionKey session) {
        boolean deleted =
                records.snapshot(
                        ManagedProfileStore.primaryThread(session).storageKey(),
                        tx ->
                                tx.get("platform:lifecycle") != null
                                        && "deleted".equals(tx.get("platform:lifecycle").asText()));
        return deleted
                && platform.call("sandbox-settled", Map.of("session", session))
                        .path("settled")
                        .asBoolean();
    }

    /** Translate durable platform deletion intents; resource retries remain inside SandboxBindings. */
    public void cleanupPending() {
        for (var work : records.ready("platform-sandbox-deletions", 32)) {
            var session = DurableJson.convert(work.value(), SessionKey.class);
            boolean complete = false;
            try {
                if (mayDelete(session)) {
                    var resource = binding(platform.profile(session));
                    if (!session.equals(session(resource))) {
                        // A shared child releases its platform ownership; it never destroys the
                        // root.
                        complete = true;
                    } else {
                        bindings.requestDeletion(resource);
                        complete = bindings.status(resource).deleted();
                    }
                }
            } catch (RuntimeException failure) {
                System.getLogger(ManagedSandboxes.class.getName())
                        .log(System.Logger.Level.WARNING, "Sandbox cleanup pending", failure);
            }
            boolean completed = complete;
            records.transaction(
                    work.scope(),
                    tx -> {
                        if (completed) tx.put("platform:cleanup", DurableJson.value("completed"));
                        tx.schedule(
                                "platform-sandbox-deletions",
                                work.workId(),
                                completed ? -1 : tx.now() + 1000,
                                work.value());
                        return null;
                    });
        }
    }

    static E2bSandboxClientOptions cloudOptions(JsonNode environment) {
        if (!"cloud".equals(environment.path("type").asText()))
            throw new IllegalArgumentException("Environment requires a cloud Sandbox");
        var config = environment.required("config");
        var options = new E2bSandboxClientOptions();
        options.setApiKey(config.path("apiKey").asText(System.getenv("E2B_API_KEY")));
        if (options.getApiKey() == null || options.getApiKey().isBlank())
            throw new IllegalArgumentException("Sandbox credential unavailable");
        if (config.hasNonNull("apiBaseUrl"))
            options.setApiBaseUrl(config.get("apiBaseUrl").asText());
        if (config.hasNonNull("domain")) options.setDomain(config.get("domain").asText());
        if (config.hasNonNull("templateId"))
            options.setTemplateId(config.get("templateId").asText());
        options.setWorkspaceRoot(config.path("workspaceRoot").asText("/workspace"));
        options.setSandboxTimeoutSeconds(config.path("timeoutSeconds").asInt(600));
        options.setRecreateOnConnectFailure(false);
        if (config.hasNonNull("envdBaseUrl"))
            options.setEnvdBaseUrl(config.get("envdBaseUrl").asText());
        return options;
    }

    /** Stop this host's maintenance; never destroy an active external resource on process exit. */
    public void close() {
        maintenance.shutdownNow();
        try {
            maintenance.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            bindings.close();
        }
    }
}
