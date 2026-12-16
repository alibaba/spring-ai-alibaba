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

import static io.ma.managed.server.durable.ManagedAccess.DIRECTORY;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordStore;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Shared by all replicas. Never store bearer tokens, Vault values or model credentials. */
final class PlatformDirectory {
    private static final long ACCESS_MS = 3600000;
    private final RecordStore records;

    PlatformDirectory(RecordStore records) {
        this.records = records;
    }

    private static String login(String bearer) {
        if (!bearer.startsWith("Bearer ")) throw new SecurityException("Expected bearer");
        return "login:" + ObjectStore.digest(bearer.substring(7).getBytes(StandardCharsets.UTF_8));
    }

    private static String releaseKey(String owner, String agent) {
        return "release:" + DurableJson.hash(List.of(owner, agent));
    }

    JsonNode release(String owner, String agent) {
        return records.snapshot(DIRECTORY, tx -> tx.get(releaseKey(owner, agent)));
    }

    String select(String owner, String agent, int version, String pointer) {
        return records.snapshot(
                DIRECTORY,
                tx -> {
                    var ref = tx.get(pointer);
                    var head = tx.get(releaseKey(owner, agent));
                    if (ref == null || head == null) return null;
                    boolean historical = version > 0 && version < head.path("version").asInt();
                    if (!historical
                            && head.path("revision").asLong() != ref.path("revision").asLong())
                        return null;
                    return ref.required("digest").asText();
                });
    }

    JsonNode account(String user, String bearer) {
        return records.snapshot(
                DIRECTORY,
                tx -> {
                    var account = tx.get("account:" + user);
                    if (account != null && account.path("disabled").asBoolean())
                        throw new SecurityException("Account disabled");
                    var identity = bearer == null ? account : tx.get(login(bearer));
                    if (identity == null) return null;
                    if (identity.path("revoked").asBoolean()
                            || !user.equals(identity.required("user").asText())
                            || identity.path("expires").asLong(Long.MAX_VALUE) <= tx.now()
                            || account != null
                                    && account.path("version").asLong()
                                            > identity.path("version").asLong())
                        throw new SecurityException("Login revoked");
                    if (identity.path("until").asLong() <= tx.now()) return null;
                    return account == null ? identity : account;
                });
    }

    void remember(JsonNode verified, String bearer) {
        records.transaction(
                DIRECTORY,
                tx -> {
                    String key = "account:" + verified.required("user").asText();
                    var current = tx.get(key);
                    if (current != null
                            && (current.path("disabled").asBoolean()
                                    || current.path("version").asLong()
                                            > verified.path("version").asLong()))
                        throw new SecurityException("Account changed");
                    var entry =
                            ((ObjectNode) verified.deepCopy()).put("until", tx.now() + ACCESS_MS);
                    tx.put(
                            key,
                            entry.deepCopy()
                                    .put(
                                            "revision",
                                            current == null
                                                    ? 0
                                                    : current.path("revision").asLong()));
                    if (bearer != null) {
                        String part = login(bearer);
                        var prior = tx.get(part);
                        if (prior != null && prior.path("revoked").asBoolean())
                            throw new SecurityException("Login revoked");
                        tx.put(
                                part,
                                entry.put(
                                        "revision",
                                        prior == null ? 0 : prior.path("revision").asLong()));
                    }
                    return null;
                });
    }

    /** Acknowledge only after the shared projection commit. */
    void apply(JsonNode changes) {
        if (!changes.isArray()) throw new IllegalArgumentException("Expected change batch");
        records.transaction(
                DIRECTORY,
                tx -> {
                    for (var change : changes) {
                        var fact = change.path("payload");
                        if (fact.isMissingNode() || fact.isNull()) {
                            continue;
                        }
                        String kind = fact.required("kind").asText();
                        String part =
                                switch (kind) {
                                    case "policy" -> "policy:" + fact.required("scope_id").asText();
                                    case "login" ->
                                            "login:" + fact.required("fingerprint").asText();
                                    case "account" -> "account:" + fact.required("user").asText();
                                    case "release" ->
                                            releaseKey(
                                                    fact.required("owner").asText(),
                                                    fact.required("agent").asText());
                                    default ->
                                            throw new IllegalArgumentException(
                                                    "Unknown platform fact");
                                };
                        var prior = tx.get(part);
                        if (kind.equals("policy")) {
                            long issued = fact.required("issued_at").asLong();
                            if (prior == null || prior.path("issued_at").asLong() < issued)
                                tx.put(part, fact);
                            continue;
                        }
                        long revision = fact.required("revision").asLong();
                        if (prior != null && prior.path("revision").asLong() >= revision) {
                            if ("release".equals(kind)
                                    && prior.path("revision").asLong() == revision
                                    && tx.get(
                                                    ManagedRevisions.pointer(
                                                            fact.path("owner").asText(),
                                                            fact.path("agent").asText(),
                                                            "private",
                                                            0))
                                            == null)
                                tx.schedule(ManagedRevisions.QUEUE, part, tx.now(), prior);
                            continue;
                        }
                        var value =
                                ((ObjectNode) fact.deepCopy()).put("until", tx.now() + ACCESS_MS);
                        if (kind.equals("release")
                                && prior != null
                                && prior.path("version").asInt() > value.path("version").asInt())
                            value.set("version", prior.required("version"));
                        tx.put(part, value);
                        if (kind.equals("release")
                                && value.path("version").asInt() > 0
                                && value.path("agent").asText().matches("[0-9a-fA-F-]{36}")) {
                            tx.schedule(ManagedRevisions.QUEUE, part, tx.now(), value);
                        }
                        if (kind.equals("login") && !value.path("revoked").asBoolean()) {
                            String user = "account:" + value.required("user").asText();
                            var account = tx.get(user);
                            if (account == null
                                    || (account.path("revision").asLong() < revision
                                            && account.path("version").asLong()
                                                    <= value.path("version").asLong()))
                                tx.put(
                                        user,
                                        value.deepCopy()
                                                .remove(
                                                        List.of(
                                                                "expires",
                                                                "fingerprint",
                                                                "revoked")));
                        }
                    }
                    return null;
                });
    }
}
