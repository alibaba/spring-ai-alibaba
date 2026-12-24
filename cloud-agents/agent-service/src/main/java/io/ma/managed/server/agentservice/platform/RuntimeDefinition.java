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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.ObjectStore;
import io.ma.managed.server.durable.ManagedProfile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Compiles the admitted revision into a public execution contract. Never export raw mounts. */
final class RuntimeDefinition {
    static final String READ = "read_resource";

    private RuntimeDefinition() {}

    private static ObjectNode object() {
        return (ObjectNode) DurableJson.value(Map.of());
    }

    private static String digest(String text) {
        return ObjectStore.digest(text.getBytes(StandardCharsets.UTF_8));
    }

    static String route(JsonNode model) {
        var parts = new ArrayList<String>();
        for (String field : List.of("provider", "api", "id", "baseUrl", "credentialEnv")) {
            var part = model.path(field).asText("");
            if (part.indexOf(0) >= 0) throw new IllegalArgumentException("Invalid model route");
            parts.add(part);
        }
        return digest(String.join("\0", parts));
    }

    private static List<String> names(JsonNode object) {
        var names = new ArrayList<String>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static Set<String> enabled(ManagedProfile p) {
        var enabled = new TreeSet<String>();
        for (var skill : p.resolved().path("agentSnapshot").path("skills")) {
            String name = skill.path("name").asText("");
            if (name.isBlank()) name = skill.path("id").asText("");
            if (name.isBlank() || name.contains("/") || name.contains("\\") || name.startsWith("."))
                throw new IllegalArgumentException("Invalid published skill");
            enabled.add(name);
        }
        return enabled;
    }

    private static boolean allowed(String path, Set<String> enabled) {
        if (path.isBlank()
                || path.length() > 512
                || path.contains("\\")
                || path.chars().anyMatch(Character::isISOControl)) return false;
        String[] parts = path.split("/", -1);
        for (var component : parts)
            if (component.isBlank() || component.startsWith(".")) return false;
        if ("skills".equalsIgnoreCase(parts[0]))
            return parts.length >= 3 && "skills".equals(parts[0]) && enabled.contains(parts[1]);
        return true;
    }

    static ObjectNode manifest(ManagedProfile p) {
        var frozen = p.resolved();
        var spec = frozen.path("agentSnapshot");
        var out =
                object().put("definitionVersion", p.binding().definitionVersion())
                        .put("modelRoute", route(p.model()))
                        .put("modelConfigVersion", DurableJson.hash(p.model()));
        var release = frozen.path("session").path("agentVersion");
        if (release.isIntegralNumber()) out.set("agentVersion", release);
        if (spec.path("workspaceBinding").path("version").isIntegralNumber())
            out.set("workspaceVersion", spec.path("workspaceBinding").get("version"));
        var enabled = enabled(p);
        var files = new TreeMap<String, String>();
        frozen.path("definitionFiles")
                .fields()
                .forEachRemaining(
                        entry -> {
                            String path = entry.getKey();
                            if (!allowed(path, enabled)) return;
                            if (!entry.getValue().isTextual())
                                throw new IllegalArgumentException(
                                        "Published resource must be text");
                            files.put(path, digest(entry.getValue().textValue()));
                        });
        if (!files.isEmpty()) out.set("files", DurableJson.value(files));
        for (String skill : enabled) {
            String prefix = "skills/" + skill + "/";
            if (!files.containsKey(prefix + "SKILL.md"))
                throw new IllegalArgumentException("Enabled skill has no frozen SKILL.md");
            var packageFiles = new TreeMap<String, String>();
            files.forEach(
                    (path, hash) -> {
                        if (path.startsWith(prefix)) packageFiles.put(path, hash);
                    });
            out.withObject("/skills").put(skill, DurableJson.hash(packageFiles));
        }
        return out;
    }

    static JsonNode read(ManagedProfile p, String path) {
        var file = p.resolved().path("definitionFiles").path(path);
        if (!allowed(path, enabled(p)) || !file.isTextual())
            throw new SecurityException("Resource is not in the frozen workspace");
        return object().put("path", path)
                .put("sha256", digest(file.textValue()))
                .put("content", file.textValue());
    }

    static void checkModel(ManagedProfile p, String harness) {
        String expected = "codex".equals(harness) ? "openai-responses" : "openai-completions";
        if (!expected.equals(p.model().required("api").asText())) {
            throw new IllegalArgumentException(harness + " requires " + expected);
        }
    }

    static ObjectNode freeze(ManagedProfile p, JsonNode binding) {
        var frozen = p.resolved();
        var spec = frozen.required("agentSnapshot");
        var def =
                object().put("id", frozen.required("session").required("agentId").asText())
                        .put("version", p.binding().definitionVersion())
                        .put("harness", binding.required("harness").asText())
                        .put("stateVersion", "1")
                        .put("instructions", spec.path("system").asText(""))
                        .put("model", p.model().required("id").asText())
                        .put("maxSteps", spec.path("maxIters").asInt(100));
        var tools = def.putArray("tools");
        for (String name : p.tools().keySet().stream().sorted().toList()) {
            var tool = p.tools().get(name);
            if (tool.permission() == ManagedProfile.Permission.DENY) continue;
            // Only export individual
            // admitted targets so every execution has its own authorization and receipt.
            if (tool.kind() == ManagedProfile.Kind.BATCH) continue;
            var target =
                    tools.addObject()
                            .put("name", name)
                            .put("description", tool.schema().path("description").asText(""))
                            .put("approval", tool.permission() == ManagedProfile.Permission.ASK);
            target.set("schema", tool.schema().required("parameters"));
            if (tool.kind() == ManagedProfile.Kind.CHILD)
                target.withObject("/metadata").put("childTask", true);
            if (tool.kind() == ManagedProfile.Kind.MEMORY
                    || tool.kind() == ManagedProfile.Kind.CHILD
                    || tool.kind() == ManagedProfile.Kind.REVIEW) target.put("route", "callback");
            else if ((tool.kind() == ManagedProfile.Kind.SANDBOX
                            || tool.kind() == ManagedProfile.Kind.DEVICE
                            || tool.kind() == ManagedProfile.Kind.ISSUE
                            || tool.kind() == ManagedProfile.Kind.MCP)
                    && !binding.path("hands").asText("").isBlank()) {
                target.put("route", "hands").put("target", binding.required("hands").asText());
                if (frozen.path("personalExecution").asBoolean()
                        && tool.kind() == ManagedProfile.Kind.SANDBOX
                        && List.of("read_file", "write_file").contains(name))
                    target.withObject("/metadata").put("portable", true);
                target.withObject("/metadata")
                        .put("sessionNamespace", p.session().key().namespace())
                        .put("binding", p.binding(name, "hands").digest());
            } else throw new IllegalArgumentException("No remote binding for " + name);
        }
        checkModel(p, binding.required("harness").asText());
        def.put("modelRoute", route(p.model()));
        var params = def.putObject("modelOptions");
        if (p.model().has("parameters"))
            params.setAll((ObjectNode) p.model().required("parameters"));
        if (p.model().has("outputLimit") && !params.has("maxTokens"))
            params.set("maxTokens", p.model().get("outputLimit"));
        if (params.isEmpty()) def.remove("modelOptions");
        var manifest = manifest(p);
        var metadata = def.putObject("metadata");
        metadata.set("resources", manifest);
        if (binding.hasNonNull("harnessVersion"))
            metadata.set("harnessVersion", binding.get("harnessVersion"));
        if (frozen.path("personalExecution").asBoolean()
                && !p.collaborative()
                && !p.session().key().sessionId().startsWith("child-"))
            metadata.put("personalExecution", true);
        if (manifest.has("skills")) def.set("skills", manifest.required("skills"));
        if (manifest.has("files")) {
            if (p.tools().containsKey(READ))
                throw new IllegalArgumentException("Reserved resource tool name");
            var files = manifest.required("files");
            var description =
                    "Read a published, read-only workspace resource by exact path. Read"
                            + " relevant SKILL.md instructions before using a Skill. Paths: "
                            + DurableJson.value(names(files));
            var tool =
                    tools.addObject()
                            .put("name", READ)
                            .put("description", description)
                            .put("route", "callback");
            var schema =
                    tool.putObject("schema")
                            .put("type", "object")
                            .put("additionalProperties", false);
            schema.putArray("required").add("path");
            schema.putObject("properties")
                    .putObject("path")
                    .put("type", "string")
                    .set("enum", DurableJson.value(names(files)));
        }
        return def;
    }
}
