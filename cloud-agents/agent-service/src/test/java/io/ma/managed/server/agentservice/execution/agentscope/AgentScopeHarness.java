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
package io.ma.managed.server.agentservice.execution.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.skill.SkillFilter;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.skill.WorkspaceSkillRepository;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedStageTiming;
import io.ma.managed.server.web.catalog.spec.AgentSpecCodec;
import io.ma.managed.server.web.managed.AgentVersionSnapshot;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/** Session creation, checkpoint recovery and Harness resolution use the same frozen profile. */
public final class AgentScopeHarness {
    private AgentScopeHarness() {}

    public static DurableRuntime.Builder builder(
            SessionBackend backend, ManagedProfileStore profiles, LiveEvents liveEvents) {
        return DurableRuntime.builder()
                .backend(backend)
                .liveEvents(liveEvents)
                .definitionResolver(
                        (key, name) -> {
                            var definition = profiles.get(key).binding();
                            if (!name.equals(definition.harness()))
                                throw new IllegalArgumentException("Definition differs");
                            return definition;
                        })
                .checkpoints(ManagedProfile.HARNESS, AgentScopeCheckpoints::restore);
    }

    public static DurableRuntime runtime(
            SessionBackend backend,
            ManagedProfileStore profiles,
            Function<JsonNode, Model> models,
            Executor hands,
            Executor platform,
            int parallelism,
            LiveEvents liveEvents) {
        return builder(backend, profiles, liveEvents)
                .resolver(
                        ManagedProfile.HARNESS,
                        definition -> {
                            var profile = profiles.get(definition.key().session());
                            if (!"main".equals(definition.key().threadId())
                                    || !definition.binding().equals(profile.binding())
                                    || !AgentScopeCheckpointCodec.STATE_VERSION.equals(
                                            definition.stateVersion()))
                                throw new DurableException(
                                        DurableException.Code.INCOMPATIBLE,
                                        "Managed frozen definition mismatch");
                            return adapter(profile, models);
                        })
                .executor("hands", hands)
                .executor("platform", platform)
                .parallelism(parallelism)
                .build();
    }

    static AgentScopeAdapter adapter(ManagedProfile profile, Function<JsonNode, Model> models) {
        return AgentScopeAdapter.forHarness(
                        binding -> {
                            var definition = profile.resolved().required("agentSnapshot");
                            var spec = DurableJson.convert(definition, AgentVersionSnapshot.class);
                            var toolkit = new Toolkit();
                            var permissions =
                                    PermissionContextState.builder().mode(PermissionMode.BYPASS);
                            var policies = AgentSpecCodec.toPermissionPolicyMap(spec.tools());
                            policies.forEach(
                                    (name, policy) ->
                                            rule(
                                                    permissions,
                                                    name,
                                                    switch (policy) {
                                                        case "deny" ->
                                                                ManagedProfile.Permission.DENY;
                                                        case "always_ask" ->
                                                                ManagedProfile.Permission.ASK;
                                                        default -> ManagedProfile.Permission.ALLOW;
                                                    }));
                            profile.tools()
                                    .forEach(
                                            (name, tool) ->
                                                    rule(permissions, name, tool.permission()));
                            var files =
                                    new RemoteFilesystem(binding.workspace(), List.of("workspace"));
                            var definitions = profile.resolved().path("definitionFiles");
                            try (var timing =
                                    ManagedStageTiming.start(
                                            "brain.workspace", binding.context().getTurnId())) {
                                boolean initialized =
                                        files.read(
                                                        binding.context(),
                                                        "/workspace/.managed-definition-ready",
                                                        0,
                                                        1)
                                                .isSuccess();
                                if (!initialized && definitions.isObject())
                                    definitions
                                            .fields()
                                            .forEachRemaining(
                                                    entry -> {
                                                        Path path =
                                                                Path.of(entry.getKey()).normalize();
                                                        if (path.isAbsolute()
                                                                || path.startsWith(".."))
                                                            throw new IllegalArgumentException(
                                                                    "Definition path must be"
                                                                            + " relative");
                                                        String target =
                                                                "/workspace/"
                                                                        + path.toString()
                                                                                .replace('\\', '/');
                                                        if (!files.read(
                                                                        binding.context(),
                                                                        target,
                                                                        0,
                                                                        1)
                                                                .isSuccess()) {
                                                            var result =
                                                                    files.write(
                                                                            binding.context(),
                                                                            target,
                                                                            entry.getValue()
                                                                                    .asText());
                                                            if (result.error() != null)
                                                                throw new IllegalStateException(
                                                                        "Unable to stage frozen"
                                                                                + " definition");
                                                        }
                                                    });
                                if (!initialized) {
                                    var initializedResult =
                                            files.write(
                                                    binding.context(),
                                                    "/workspace/.managed-definition-ready",
                                                    profile.binding().definitionVersion());
                                    if (initializedResult.error() != null)
                                        throw new IllegalStateException(
                                                "Definition initialization could not be persisted");
                                }
                            }
                            var builder =
                                    HarnessAgent.builder()
                                            .name(
                                                    spec.name() == null
                                                            ? "managed-agent"
                                                            : spec.name())
                                            .sysPrompt(spec.system() == null ? "" : spec.system())
                                            .model(models.apply(profile.model()))
                                            .maxIters(
                                                    spec.maxIters() == null ? 100 : spec.maxIters())
                                            .toolkit(toolkit)
                                            .toolsConfig(
                                                    AgentSpecCodec.managedToolsConfig(
                                                            spec.tools(), spec.mcpServers()))
                                            .permissionContext(permissions.build())
                                            .disableShellTool()
                                            .disableFilesystemTools()
                                            .disableWebTools()
                                            .disableSubagents()
                                            .disableDynamicSubagents()
                                            .disableDefaultWorkspaceSkills()
                                            .workspace("/workspace")
                                            .abstractFilesystem(files);
                            if (profile.collaborative()) {
                                builder.disableMemoryTools()
                                        .disableMemoryHooks()
                                        .disableDynamicSkills();
                            } else {
                                builder.enableLongTermMemory()
                                        .skillRepositories(
                                                List.of(
                                                        new WorkspaceSkillRepository(
                                                                files,
                                                                "/workspace/skills",
                                                                "managed-definition",
                                                                false)))
                                        .skillFilter(
                                                AgentSpecCodec.workspaceSkillNames(spec.skills())
                                                                .isEmpty()
                                                        ? SkillFilter.none()
                                                        : SkillFilter.only(
                                                                AgentSpecCodec.workspaceSkillNames(
                                                                                spec.skills())
                                                                        .toArray(String[]::new)));
                            }
                            if (definition.hasNonNull("contextPolicy"))
                                builder.contextPolicy(
                                        DurableJson.convert(
                                                definition.get("contextPolicy"),
                                                ContextPolicy.class));
                            return builder;
                        },
                        profile.bindings())
                .withThinking(new AgentScopeAdapter.ThinkingPolicy(true, false));
    }

    private static void rule(
            PermissionContextState.Builder permissions,
            String name,
            ManagedProfile.Permission value) {
        PermissionBehavior behavior =
                switch (value) {
                    case DENY -> PermissionBehavior.DENY;
                    case ASK -> PermissionBehavior.ASK;
                    case ALLOW -> PermissionBehavior.ALLOW;
                };
        var rule = new PermissionRule(name, null, behavior, "managed-definition");
        switch (value) {
            case DENY -> permissions.addDenyRule(name, rule);
            case ASK -> permissions.addAskRule(name, rule);
            case ALLOW -> permissions.addAllowRule(name, rule);
        }
    }
}
