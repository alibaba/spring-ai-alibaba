/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations.
 */
package io.ma.managed.server.agentservice.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Platform-owned resources use the configured Durable stores; no second storage stack. */
public final class ManagedResources {
    public static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private final RecordStore records;
    private final ObjectStore objects;

    public ManagedResources(RecordStore records, ObjectStore objects) {
        this.records = records;
        this.objects = objects;
    }

    public Object request(
            SessionKey session, String operation, JsonNode payload, String requestId) {
        return switch (operation) {
            case "file.put" -> upload(session, payload, requestId);
            case "file.get" -> publicFile(file(session, payload.required("id").asText()));
            case "file.content" -> {
                var file = file(session, payload.required("id").asText());
                var reference =
                        DurableJson.convert(file.required("object"), ObjectStore.Reference.class);
                if (!DurableJson.hash(session).equals(reference.scope()))
                    throw new SecurityException("File scope differs");
                var result = publicFile(file);
                result.put("base64", Base64.getEncoder().encodeToString(objects.read(reference)));
                yield result;
            }
            case "files", "artifacts" ->
                    records.snapshot(
                            session.storageKey(),
                            tx -> {
                                String prefix =
                                        operation.equals("files")
                                                ? "platform:file:"
                                                : "platform:artifact:";
                                int limit = payload.path("limit").asInt(100);
                                if (limit < 1 || limit > 1000)
                                    throw new IllegalArgumentException("Limit must be 1..1000");
                                var parts =
                                        tx.parts(prefix, payload.path("after").asText(""), limit);
                                var data =
                                        parts.stream()
                                                .map(RecordStore.Part::value)
                                                .filter(v -> !v.path("deleted").asBoolean())
                                                .map(
                                                        v ->
                                                                operation.equals("files")
                                                                        ? publicFile(v)
                                                                        : v)
                                                .toList();
                                var page = new LinkedHashMap<String, Object>();
                                page.put("data", data);
                                page.put(
                                        "nextCursor",
                                        parts.size() == limit
                                                ? parts.get(parts.size() - 1).key()
                                                : null);
                                return page;
                            });
            case "artifact.get" -> artifact(session, payload.required("id").asText());
            case "artifact.publish" -> {
                var file = file(session, payload.required("fileId").asText());
                String id = DurableJson.hash(requestId);
                yield records.transaction(
                        session.storageKey(),
                        tx -> {
                            var result = publicFile(file);
                            result.put("fileId", file.required("id").asText());
                            result.put("id", id);
                            var existing = tx.get("platform:artifact:" + id);
                            if (existing != null) {
                                if (!existing.path("fileId")
                                        .asText()
                                        .equals(file.required("id").asText()))
                                    throw new DurableException(
                                            DurableException.Code.CONFLICT,
                                            "Artifact request reused");
                                // Return the original receipt without resurrecting a deleted
                                // artifact.
                                var receipt = (ObjectNode) existing.deepCopy();
                                receipt.remove("deleted");
                                return receipt;
                            }
                            tx.put("platform:artifact:" + id, DurableJson.value(result));
                            return result;
                        });
            }
            case "artifact.delete" -> {
                String id = payload.required("id").asText();
                records.transaction(
                        session.storageKey(),
                        tx -> {
                            if (tx.get("platform:artifact:" + id) == null)
                                throw new DurableException(
                                        DurableException.Code.NOT_FOUND, "Artifact not found");
                            var value = (ObjectNode) tx.get("platform:artifact:" + id).deepCopy();
                            value.put("deleted", true);
                            tx.put("platform:artifact:" + id, value);
                            return null;
                        });
                yield Map.of("id", id, "deleted", true);
            }
            case "budget" ->
                    records.snapshot(
                            ManagedProfileStore.primaryThread(session).storageKey(),
                            tx -> {
                                var value = tx.get("platform:budget-config");
                                return value == null
                                        ? DurableJson.value(
                                                Map.of("revision", 0, "maxModelCalls", 100))
                                        : value;
                            });
            case "budget.set" -> {
                long calls = payload.required("maxModelCalls").asLong();
                if (calls < 1 || calls > 1000)
                    throw new IllegalArgumentException("Model calls must be 1..1000");
                yield records.transaction(
                        ManagedProfileStore.primaryThread(session).storageKey(),
                        tx -> {
                            String receipt =
                                    "platform:budget-command:" + DurableJson.hash(requestId);
                            var accepted = tx.get(receipt);
                            if (accepted != null) {
                                if (!DurableJson.hash(payload)
                                        .equals(accepted.path("digest").asText()))
                                    throw new DurableException(
                                            DurableException.Code.CONFLICT,
                                            "Budget request reused");
                                return accepted.required("result");
                            }
                            var previous = tx.get("platform:budget-config");
                            long revision =
                                    previous == null ? 0 : previous.path("revision").asLong();
                            if (revision != payload.required("expectedRevision").asLong())
                                throw new DurableException(
                                        DurableException.Code.CONFLICT, "Budget revision differs");
                            var value =
                                    DurableJson.value(
                                            Map.of(
                                                    "revision",
                                                    revision + 1,
                                                    "maxModelCalls",
                                                    calls));
                            tx.put("platform:budget-config", value);
                            tx.put(
                                    receipt,
                                    DurableJson.value(
                                            Map.of(
                                                    "digest",
                                                    DurableJson.hash(payload),
                                                    "result",
                                                    value)));
                            return value;
                        });
            }
            default -> throw new IllegalArgumentException("Unknown resource operation");
        };
    }

    private Object upload(SessionKey session, JsonNode payload, String requestId) {
        String name = payload.required("name").asText();
        String media = payload.path("mediaType").asText("application/octet-stream");
        if (name.isBlank()
                || name.length() > 1024
                || name.contains("\r")
                || name.contains("\n")
                || media.length() > 256
                || media.contains("\r")
                || media.contains("\n"))
            throw new IllegalArgumentException("Invalid file metadata");
        String encoded = payload.required("base64").asText();
        if (encoded.length() > ((MAX_FILE_BYTES + 2) / 3) * 4)
            throw new IllegalArgumentException("File exceeds 8 MiB");
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("File exceeds 8 MiB");
        var reference = objects.put(DurableJson.hash(session), bytes);
        String id = DurableJson.hash(requestId);
        return records.transaction(
                session.storageKey(),
                tx -> {
                    var value =
                            DurableJson.value(
                                    Map.of(
                                            "id",
                                            id,
                                            "name",
                                            name,
                                            "mediaType",
                                            media,
                                            "size",
                                            bytes.length,
                                            "sha256",
                                            reference.digest(),
                                            "object",
                                            reference));
                    var existing = tx.get("platform:file:" + id);
                    if (existing != null
                            && !DurableJson.hash(existing).equals(DurableJson.hash(value)))
                        throw new DurableException(
                                DurableException.Code.CONFLICT, "File request reused");
                    tx.put("platform:file:" + id, value);
                    return publicFile(value);
                });
    }

    private JsonNode file(SessionKey session, String id) {
        return required(session, "platform:file:" + DurableJson.text(id, "file ID"));
    }

    private JsonNode artifact(SessionKey session, String id) {
        return required(session, "platform:artifact:" + DurableJson.text(id, "artifact ID"));
    }

    private JsonNode required(SessionKey session, String part) {
        var value = records.snapshot(session.storageKey(), tx -> tx.get(part));
        if (value == null || value.path("deleted").asBoolean())
            throw new DurableException(DurableException.Code.NOT_FOUND, "Resource not found");
        return value;
    }

    private static ObjectNode publicFile(JsonNode value) {
        var result = (ObjectNode) value.deepCopy();
        result.remove("object");
        return result;
    }
}
