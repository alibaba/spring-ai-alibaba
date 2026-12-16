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
package io.ma.managed.server.web.catalog.spec;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.tools.McpServerConfig;
import io.agentscope.harness.agent.tools.ToolsConfig;
import io.ma.managed.server.web.catalog.spec.AgentSpecTypes.AgentToolset;
import io.ma.managed.server.web.catalog.spec.AgentSpecTypes.McpServerSpec;
import io.ma.managed.server.web.catalog.spec.AgentSpecTypes.PermissionPolicy;
import io.ma.managed.server.web.catalog.spec.AgentSpecTypes.SkillRef;
import io.ma.managed.server.web.catalog.spec.AgentSpecTypes.ToolConfigEntry;
import io.ma.managed.server.web.catalog.spec.AgentSpecTypes.ToolDefaultConfig;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Converts Agent body tool/MCP/skills structures to harness {@link ToolsConfig} and policy maps. */
public final class AgentSpecCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AgentSpecCodec() {}

    /** Default toolset: all builtins enabled, always_allow. */
    public static List<AgentToolset> defaultToolsets() {
        return List.of(
                new AgentToolset(
                        AgentSpecTypes.TOOLSET_AGENT,
                        new ToolDefaultConfig(
                                true, PermissionPolicy.of(AgentSpecTypes.POLICY_ALWAYS_ALLOW)),
                        null,
                        null));
    }

    /** Validate MCP references, but leave connection and execution to the Managed platform. */
    public static ToolsConfig managedToolsConfig(
            List<AgentToolset> tools, List<McpServerSpec> servers) {
        var config = toToolsConfig(tools, servers);
        config.setMcpServers(Map.of());
        return config;
    }

    /** Derives harness {@code tools.json} content from Agent body toolsets + mcpServers. */
    public static ToolsConfig toToolsConfig(
            List<AgentToolset> tools, List<McpServerSpec> mcpServers) {
        ToolsConfig cfg = new ToolsConfig();
        List<String> allow = new ArrayList<>();
        List<String> deny = new ArrayList<>();
        boolean hasAgentToolset = false;

        if (tools != null) {
            for (AgentToolset ts : tools) {
                if (ts == null || ts.type() == null) {
                    continue;
                }
                if (AgentSpecTypes.TOOLSET_AGENT.equals(ts.type())) {
                    hasAgentToolset = true;
                    boolean defaultEnabled =
                            ts.defaultConfig() == null
                                    || ts.defaultConfig().enabled() == null
                                    || Boolean.TRUE.equals(ts.defaultConfig().enabled());
                    cfg.setDefaultToolsEnabled(defaultEnabled);
                    if (ts.configs() != null && !ts.configs().isEmpty()) {
                        for (ToolConfigEntry c : ts.configs()) {
                            if (c == null || c.name() == null || c.name().isBlank()) {
                                continue;
                            }
                            boolean enabled = c.enabled() != null ? c.enabled() : defaultEnabled;
                            String harnessName = toHarnessToolName(c.name());
                            if (enabled && !defaultEnabled) {
                                allow.add(harnessName);
                            } else if (!enabled) {
                                deny.add(harnessName);
                            }
                        }
                    }
                }
            }
        }

        if (hasAgentToolset && !allow.isEmpty()) {
            cfg.setAllow(allow);
        }
        if (!deny.isEmpty()) {
            cfg.setDeny(deny);
        }

        Map<String, McpServerConfig> mcp = new LinkedHashMap<>();
        if (mcpServers != null) {
            for (McpServerSpec s : mcpServers) {
                if (s == null
                        || s.name() == null
                        || !s.name().matches("[A-Za-z0-9_-]{1,64}")
                        || s.name().contains("__")) {
                    throw new IllegalArgumentException("Invalid MCP connection name");
                }
                if (mcp.containsKey(s.name())) {
                    throw new IllegalArgumentException("Duplicate MCP server: " + s.name());
                }
                McpServerConfig server = toMcpServerConfig(s);
                server.setPrefixToolNames(true);
                server.setRequired(!Boolean.FALSE.equals(s.required()));
                if (tools != null) {
                    for (AgentToolset ts : tools) {
                        if (ts == null
                                || !AgentSpecTypes.TOOLSET_MCP.equals(ts.type())
                                || !s.name().equals(ts.mcpServerName())) continue;
                        boolean enabled =
                                ts.defaultConfig() == null
                                        || !Boolean.FALSE.equals(ts.defaultConfig().enabled());
                        server.setDefaultToolsEnabled(enabled);
                        List<String> include = new ArrayList<>();
                        List<String> exclude =
                                new ArrayList<>(
                                        s.disableTools() == null ? List.of() : s.disableTools());
                        if (ts.configs() != null)
                            for (ToolConfigEntry entry : ts.configs()) {
                                if (entry == null || entry.name() == null || entry.name().isBlank())
                                    continue;
                                boolean entryEnabled =
                                        entry.enabled() == null ? enabled : entry.enabled();
                                if (!entryEnabled) exclude.add(entry.name());
                                else if (!enabled) include.add(entry.name());
                            }
                        if (!enabled) {
                            if (s.enableTools() != null && !s.enableTools().isEmpty())
                                include.retainAll(s.enableTools());
                            server.setEnableTools(include);
                        }
                        server.setDisableTools(exclude);
                    }
                }
                mcp.put(s.name(), server);
            }
        }
        if (tools != null)
            for (AgentToolset ts : tools) {
                if (ts != null
                        && AgentSpecTypes.TOOLSET_MCP.equals(ts.type())
                        && !mcp.containsKey(ts.mcpServerName())) {
                    throw new IllegalArgumentException(
                            "Undeclared MCP server: " + ts.mcpServerName());
                }
            }
        if (!mcp.isEmpty()) {
            cfg.setMcpServers(mcp);
        }
        return cfg;
    }

    /** Default policy for native tools, shared by Java and protocol-based Brain assembly. */
    public static String defaultAgentPermissionPolicy(List<AgentToolset> tools) {
        String policy = AgentSpecTypes.POLICY_ALWAYS_ALLOW;
        if (tools == null) return policy;
        for (var toolset : tools) {
            if (toolset == null || !AgentSpecTypes.TOOLSET_AGENT.equals(toolset.type())) continue;
            String configured = policyType(toolset.defaultConfig());
            if (configured != null) policy = configured;
            if (toolset.defaultConfig() != null
                    && Boolean.FALSE.equals(toolset.defaultConfig().enabled()))
                policy = AgentSpecTypes.POLICY_DENY;
        }
        return policy;
    }

    /** Flattens per-tool permission policies for ToolConfirmationMiddleware. */
    public static Map<String, String> toPermissionPolicyMap(List<AgentToolset> tools) {
        Map<String, String> out = new LinkedHashMap<>();
        if (tools == null) {
            return out;
        }
        for (AgentToolset ts : tools) {
            if (ts == null) continue;
            boolean isMcp = AgentSpecTypes.TOOLSET_MCP.equals(ts.type());
            if (!isMcp && !AgentSpecTypes.TOOLSET_AGENT.equals(ts.type())) continue;
            String prefix = isMcp ? ts.mcpServerName() + "__" : "";
            String defaultPolicy = policyType(ts.defaultConfig());
            if (defaultPolicy == null)
                defaultPolicy =
                        isMcp
                                ? AgentSpecTypes.POLICY_ALWAYS_ASK
                                : AgentSpecTypes.POLICY_ALWAYS_ALLOW;
            boolean defaultEnabled =
                    ts.defaultConfig() == null
                            || !Boolean.FALSE.equals(ts.defaultConfig().enabled());
            if (isMcp)
                out.put(prefix + "*", defaultEnabled ? defaultPolicy : AgentSpecTypes.POLICY_DENY);
            if (ts.configs() != null) {
                for (ToolConfigEntry c : ts.configs()) {
                    if (c == null || c.name() == null || c.name().isBlank()) {
                        continue;
                    }
                    String p =
                            c.permissionPolicy() != null && c.permissionPolicy().type() != null
                                    ? c.permissionPolicy().type()
                                    : defaultPolicy;
                    if (!(c.enabled() == null ? defaultEnabled : c.enabled()))
                        p = AgentSpecTypes.POLICY_DENY;
                    if (p != null) {
                        out.put(isMcp ? prefix + c.name() : toHarnessToolName(c.name()), p);
                    }
                }
            }
        }
        return out;
    }

    /**
     * Maps product catalog tool ids (Claude-aligned names and legacy aliases) to Harness tool
     * names.
     */
    public static String toHarnessToolName(String productName) {
        if (productName == null || productName.isBlank()) {
            return productName;
        }
        return switch (productName) {
            case "bash", "shell" -> "execute";
            case "read" -> "read_file";
            case "write" -> "write_file";
            case "edit" -> "edit_file";
            case "glob" -> "glob_files";
            case "grep" -> "grep_files";
            case "list_dir" -> "list_files";
            default -> productName;
        };
    }

    /** Builds agent_toolset from a flat allow list (e.g. AI draft suggested tools). */
    public static List<AgentToolset> toolsetsFromAllowList(List<String> allow) {
        if (allow == null || allow.isEmpty()) {
            return defaultToolsets();
        }
        List<ToolConfigEntry> configs = new ArrayList<>();
        for (String name : allow) {
            if (name == null || name.isBlank()) {
                continue;
            }
            configs.add(
                    new ToolConfigEntry(
                            name, true, PermissionPolicy.of(AgentSpecTypes.POLICY_ALWAYS_ALLOW)));
        }
        return List.of(
                new AgentToolset(
                        AgentSpecTypes.TOOLSET_AGENT,
                        new ToolDefaultConfig(
                                true, PermissionPolicy.of(AgentSpecTypes.POLICY_ALWAYS_ALLOW)),
                        configs,
                        null));
    }

    public static List<SkillRef> workspaceSkills(List<String> names) {
        if (names == null || names.isEmpty()) {
            return List.of();
        }
        List<SkillRef> out = new ArrayList<>();
        for (String n : names) {
            if (n == null || n.isBlank()) {
                continue;
            }
            out.add(new SkillRef(AgentSpecTypes.SKILL_WORKSPACE, n, null, null));
        }
        return out;
    }

    public static List<String> workspaceSkillNames(List<SkillRef> skills) {
        if (skills == null || skills.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (SkillRef s : skills) {
            if (s == null) {
                continue;
            }
            // Marketplace installs are materialized into workspace skills/; enable by name/id.
            if (AgentSpecTypes.SKILL_WORKSPACE.equals(s.type())
                    || AgentSpecTypes.SKILL_MARKETPLACE.equals(s.type())
                    || s.type() == null
                    || s.type().isBlank()) {
                String n = s.name() != null && !s.name().isBlank() ? s.name() : s.id();
                if (n != null && !n.isBlank()) {
                    out.add(n);
                }
            }
        }
        return out;
    }

    public static String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize agent spec field", e);
        }
    }

    public static <T> T readJson(String json, TypeReference<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse agent spec field", e);
        }
    }

    public static List<AgentToolset> readTools(String json) {
        List<AgentToolset> list = readJson(json, new TypeReference<>() {});
        return list != null ? list : List.of();
    }

    public static List<McpServerSpec> readMcpServers(String json) {
        List<McpServerSpec> list = readJson(json, new TypeReference<>() {});
        return list != null ? list : List.of();
    }

    public static List<SkillRef> readSkills(String json) {
        List<SkillRef> list = readJson(json, new TypeReference<>() {});
        return list != null ? list : List.of();
    }

    public static AgentSpecTypes.MultiagentSpec readMultiagent(String json) {
        return readJson(json, new TypeReference<>() {});
    }

    private static String policyType(ToolDefaultConfig cfg) {
        if (cfg == null || cfg.permissionPolicy() == null) {
            return null;
        }
        return cfg.permissionPolicy().type();
    }

    private static McpServerConfig toMcpServerConfig(McpServerSpec s) {
        McpServerConfig c = new McpServerConfig();
        String transport = s.transport();
        if (transport == null || transport.isBlank()) {
            if (s.url() != null && !s.url().isBlank()) {
                transport = "http";
            } else if (s.command() != null && !s.command().isBlank()) {
                transport = "stdio";
            } else {
                transport = "http";
            }
        }
        c.setTransport(transport);
        c.setUrl(s.url());
        c.setCommand(s.command());
        c.setArgs(s.args());
        c.setEnv(s.env());
        c.setHeaders(s.headers());
        c.setQueryParams(s.queryParams());
        c.setEnableTools(s.enableTools());
        c.setDisableTools(s.disableTools());
        if (s.initializationTimeout() != null && !s.initializationTimeout().isBlank())
            c.setInitializationTimeout(java.time.Duration.parse(s.initializationTimeout()));
        if (s.timeout() != null && !s.timeout().isBlank()) {
            c.setTimeout(java.time.Duration.parse(s.timeout()));
        }
        return c;
    }
}
