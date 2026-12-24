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
import com.alibaba.agentrt.client.ServiceClient;
import java.util.UUID;

/** Verify the real Java wire format against the identity and workspace published from Web Chat. */
public class ManagedResourcesProbe {
    public static void main(String[] args) throws Exception {
        var service = ServiceClient.builder(System.getenv("AGENTRT_URL"))
                .apiToken(System.getenv("AGENTRT_TOKEN"))
                .tenant(System.getenv("AGENTRT_TENANT"))
                .namespace(System.getenv("AGENTRT_NAMESPACE"))
                .build();
        var resources = service.managedResources();
        var agent = resources.ensurePersonalAgent("Must not reset", "default", UUID.randomUUID().toString());
        var definition = agent.required("definition");
        String store = definition.required("defaultMemoryStoreIds").required(0).asText();
        String workspace = definition.required("workspaceId").asText();
        if (!args[0].equals(agent.required("agent").required("id").asText())
                || !"Helios".equals(definition.required("name").asText())
                || resources.agents().required("items").size() != 1
                || !"notebook-green-marker".equals(resources.memory(store, "notes/probe.md").required("content").asText())
                || resources.tools(workspace).required("mcpServers").size() != 1
                || !resources.skill(workspace, "local-skill").required("markdown").asText().contains("local-skill-marker")
                || !resources.readFile(workspace, "AGENTS.md").required("content").asText().contains("named tools")) {
            throw new AssertionError("Personal resources did not match Web and CLI");
        }
        var paired = resources.pairDevice("java-probe");
        String device = paired.required("id").asText();
        try {
            var devices = resources.devices();
            if (!paired.required("token").asText().startsWith("hands_")
                    || !devices.findValuesAsText("id").contains(device)
                    || devices.findValue("token") != null) {
                throw new AssertionError("Personal device registration or credential isolation failed");
            }
        } finally {
            resources.revokeDevice(device);
        }
        if (resources.devices().findValuesAsText("id").contains(device)) {
            throw new AssertionError("Device still present after revocation");
        }
        var session = service.managedSessions();
        var initial = session.bootstrap(args[1]);
        if (!initial.capabilities().path("fork").asBoolean()
                || initial.view().path("snapshot").path("cursor").asText().isBlank()
                || session.runs(args[1], null, 10).required("items").size() != 1
                || session.history(args[1], null, 10).required("items").isEmpty()) {
            throw new AssertionError("Inconsistent managed session");
        }
    }
}
