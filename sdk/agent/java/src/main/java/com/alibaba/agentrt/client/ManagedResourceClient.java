/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.agentrt.client;

import static com.alibaba.agentrt.client.ServiceClient.key;
import static com.alibaba.agentrt.client.ServiceClient.query;
import static com.alibaba.agentrt.client.ServiceClient.segment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Arrays;
import java.util.stream.Collectors;

/** Uses the same authenticated tenant and namespace as managedSessions(). */
public final class ManagedResourceClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ServiceClient transport;

    ManagedResourceClient(ServiceClient transport) {
        this.transport = transport;
    }

    private static String path(String path) {
        if (path.startsWith("versions/") || path.contains("\\"))
            throw new IllegalArgumentException("Invalid memory path");
        return Arrays.stream(path.split("/", -1))
                .map(ServiceClient::segment)
                .collect(Collectors.joining("/"));
    }

    public JsonNode ensurePersonalAgent(String name, String model, String requestId)
            throws IOException, InterruptedException {
        var body =
                JSON.createObjectNode()
                        .put("agentKey", "personal-default")
                        .put("displayName", name)
                        .put("personalDefaults", true);
        if (transport.tenant() != null) body.put("tenant", transport.tenant());
        if (transport.namespace() != null) body.put("namespace", transport.namespace());
        body.putObject("binding").put("kind", "managed").put("priority", 100);
        body.putObject("definition").put("name", name).put("model", model);
        return transport.request("/api/v1/agents", "POST", body, key(requestId));
    }

    public JsonNode devices() throws IOException, InterruptedException {
        return transport.request("/api/user/devices", "GET", null, null);
    }

    /** The device credential is returned only once. Do not log or blindly retry this call. */
    public JsonNode pairDevice(String name) throws IOException, InterruptedException {
        return transport.request(
                "/api/user/devices", "POST", JSON.createObjectNode().put("name", name), null);
    }

    public void revokeDevice(String id) throws IOException, InterruptedException {
        transport.request("/api/user/devices/" + segment(id), "DELETE", null, null);
    }

    public JsonNode agents() throws IOException, InterruptedException {
        return transport.request(
                "/api/v1/agents"
                        + query("tenant", transport.tenant(), "namespace", transport.namespace()),
                "GET",
                null,
                null);
    }

    public JsonNode definition(String id) throws IOException, InterruptedException {
        return transport.request(
                "/api/v1/agents/" + segment(id) + "/definition", "GET", null, null);
    }

    public JsonNode versions(String id) throws IOException, InterruptedException {
        return transport.request("/api/v1/agents/" + segment(id) + "/versions", "GET", null, null);
    }

    public JsonNode updateDefinition(String id, JsonNode definition, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/v1/agents/" + segment(id) + "/definition",
                "PATCH",
                definition,
                key(requestId));
    }

    public JsonNode version(String agent, long version) throws IOException, InterruptedException {
        return transport.request(
                "/api/v1/agents/" + segment(agent) + "/versions/" + version, "GET", null, null);
    }

    public JsonNode environments() throws IOException, InterruptedException {
        return transport.request("/api/environments", "GET", null, null);
    }

    public JsonNode activeTools(String agent) throws IOException, InterruptedException {
        return transport.request(
                "/api/agents/" + segment(agent) + "/tools/active", "GET", null, null);
    }

    public JsonNode mcpCatalog(String agent) throws IOException, InterruptedException {
        return transport.request(
                "/api/agents/" + segment(agent) + "/tools/catalog/mcp-servers", "GET", null, null);
    }

    public JsonNode adoptWorkspace(
            String agent, String workspace, long revision, long expectedVersion, String requestId)
            throws IOException, InterruptedException {
        if (revision < 1) throw new IllegalArgumentException("Workspace revision required");
        var source = definition(agent).required("definition");
        if (source.required("version").asLong() != expectedVersion)
            throw new IOException("Agent version changed");
        ObjectNode def = JSON.createObjectNode();
        for (String field :
                new String[] {
                    "version",
                    "name",
                    "description",
                    "system",
                    "model",
                    "maxIters",
                    "tools",
                    "skills",
                    "mcpServers",
                    "multiagent",
                    "defaultEnvironmentId",
                    "defaultVaultIds",
                    "defaultMemoryStoreIds"
                }) {
            if (source.has(field)) def.set(field, source.get(field));
        }
        var binding =
                def.put("workspaceId", workspace)
                        .putObject("workspaceBinding")
                        .put("version", revision);
        var previous = source.path("workspaceBinding");
        binding.put(
                "instructions",
                previous.isObject()
                        ? previous.path("instructions").asText("")
                        : source.path("system").asText(""));
        binding.set(
                "overrides",
                previous.path("overrides").isArray()
                        ? previous.path("overrides")
                        : JSON.createArrayNode());
        return updateDefinition(agent, def, requestId);
    }

    public JsonNode createStore(String name, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/memory-stores",
                "POST",
                JSON.createObjectNode().put("name", name),
                key(requestId));
    }

    public JsonNode stores() throws IOException, InterruptedException {
        return transport.request("/api/memory-stores", "GET", null, null);
    }

    public JsonNode memories(String store) throws IOException, InterruptedException {
        return transport.request(
                "/api/memory-stores/" + segment(store) + "/memories", "GET", null, null);
    }

    public JsonNode memory(String store, String name) throws IOException, InterruptedException {
        return transport.request(
                "/api/memory-stores/" + segment(store) + "/memories/" + path(name),
                "GET",
                null,
                null);
    }

    public JsonNode memoryVersions(String store, String name)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/memory-stores/" + segment(store) + "/memories/versions/" + path(name),
                "GET",
                null,
                null);
    }

    public JsonNode putMemory(
            String store, String name, String content, long expectedVersion, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/memory-stores/" + segment(store) + "/memories/" + path(name),
                "PUT",
                JSON.createObjectNode()
                        .put("content", content)
                        .put("expectedVersion", expectedVersion),
                key(requestId));
    }

    public JsonNode deleteMemory(String store, String name, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/memory-stores/" + segment(store) + "/memories/" + path(name),
                "DELETE",
                null,
                key(requestId));
    }

    public JsonNode deleteMemory(String store, String name, long expectedVersion, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/memory-stores/"
                        + segment(store)
                        + "/memories/"
                        + path(name)
                        + query("expectedVersion", expectedVersion),
                "DELETE",
                null,
                key(requestId));
    }

    public JsonNode workspaces() throws IOException, InterruptedException {
        return transport.request("/api/workspaces", "GET", null, null);
    }

    public JsonNode createWorkspace(JsonNode options, String requestId)
            throws IOException, InterruptedException {
        return transport.request("/api/workspaces", "POST", options, key(requestId));
    }

    public JsonNode files(String workspace) throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/files", "GET", null, null);
    }

    public JsonNode readFile(String workspace, String name)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/file" + query("path", name),
                "GET",
                null,
                null);
    }

    public JsonNode writeFile(String workspace, String name, String content, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/file",
                "PUT",
                JSON.createObjectNode().put("path", name).put("content", content),
                key(requestId));
    }

    public JsonNode deleteFile(String workspace, String name, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/file" + query("path", name),
                "DELETE",
                null,
                key(requestId));
    }

    public JsonNode skills(String workspace) throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/skills", "GET", null, null);
    }

    public JsonNode skill(String workspace, String name) throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/skills/" + segment(name),
                "GET",
                null,
                null);
    }

    public JsonNode putSkill(String workspace, String name, JsonNode skill, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/skills/" + segment(name),
                "PUT",
                skill,
                key(requestId));
    }

    public JsonNode deleteSkill(String workspace, String name, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/skills/" + segment(name),
                "DELETE",
                null,
                key(requestId));
    }

    public JsonNode tools(String workspace) throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/tools", "GET", null, null);
    }

    public JsonNode setTools(String workspace, JsonNode toolsAndMcpServers, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/tools",
                "PUT",
                toolsAndMcpServers,
                key(requestId));
    }

    public JsonNode publish(String workspace, String requestId)
            throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/publish",
                "POST",
                JSON.createObjectNode(),
                key(requestId));
    }

    public JsonNode revisions(String workspace) throws IOException, InterruptedException {
        return transport.request(
                "/api/workspaces/" + segment(workspace) + "/revisions", "GET", null, null);
    }
}
