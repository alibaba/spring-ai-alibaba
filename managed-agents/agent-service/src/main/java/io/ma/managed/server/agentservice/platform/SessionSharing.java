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
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Per-session grants are fenced together with the original caller recorded for each Turn. */
final class SessionSharing {
    static final String PREFIX = "Bearer channel_";
    private final RecordStore records;
    private final ManagedControlPlane control;
    private static final long MAX_AGE = 90L * 24 * 60 * 60 * 1000;

    SessionSharing(RecordStore records, ManagedControlPlane control) {
        this.records = records;
        this.control = control;
    }

    static String scope(ManagedProfile profile) {
        return ManagedProfileStore.primaryThread(profile.session().key()).storageKey();
    }

    private static ObjectNode table(RecordStore.Transaction tx, String name) {
        var entries = tx.get(name);
        return entries == null
                ? (ObjectNode) DurableJson.value(Map.of())
                : (ObjectNode) entries.deepCopy();
    }

    JsonNode actor(ManagedProfile profile, String login, String bearer) {
        boolean channel = bearer != null && bearer.startsWith(PREFIX);
        var actor =
                records.snapshot(
                        scope(profile),
                        tx -> {
                            var a =
                                    (ObjectNode)
                                            DurableJson.value(
                                                    Map.of("internal", false, "key_hash", ""));
                            String user = login;
                            if (channel) {
                                String hash = DurableJson.hash(bearer.substring(7));
                                var binding = table(tx, ManagedAccess.CHANNELS).get(hash);
                                if (binding == null
                                        || binding.path("expiresAt").asLong() <= tx.now())
                                    throw new SecurityException("Channel unavailable");
                                user = binding.required("user").asText();
                                a.put("connection", hash);
                                a.set("source", binding.required("source"));
                            }
                            a.put("user", user);
                            if (!profile.owner().equals(user)) {
                                var entry = table(tx, ManagedAccess.MEMBERS).get(user);
                                if (entry == null || entry.path("expiresAt").asLong() <= tx.now())
                                    throw new SecurityException("No active grant");
                                a.set("grant", entry.required("grant"));
                            }
                            return a;
                        });
        var account =
                control.account("userId", actor.required("user").asText(), channel ? null : bearer);
        actor.set("username", account.required("username"));
        return actor;
    }

    private static void removeBindings(ObjectNode channels, String user) {
        var iterator = channels.fields();
        while (iterator.hasNext())
            if (user.equals(iterator.next().getValue().path("user").asText())) iterator.remove();
    }

    private static long expiry(JsonNode payload, long now) {
        var deadline = payload.path("expiresAt").asLong(now + 7L * 86400000);
        if (deadline <= now || deadline > now + MAX_AGE)
            throw new IllegalArgumentException("Expiry must be within 90 days");
        return deadline;
    }

    static String role(
            RecordStore.Transaction tx, ManagedProfile profile, JsonNode actor, String action) {
        return ManagedAccess.authorize(
                tx, profile.owner(), actor, ManagedProfileStore.currentPolicy(tx), action);
    }

    Object manage(
            ManagedProfile profile, JsonNode actor, String op, JsonNode payload, String requestId) {
        if (!profile.collaborative() || actor.has("connection"))
            throw new SecurityException("Shared session login required");
        String user = actor.required("user").asText();
        boolean owner = user.equals(profile.owner());
        if (!owner && (op.equals("invite") || op.equals("revoke")))
            throw new SecurityException("Owner required");
        JsonNode target =
                op.equals("invite")
                        ? control.account("username", text(payload, "username"), null)
                        : null;
        return records.transaction(
                scope(profile),
                tx -> {
                    String role = role(tx, profile, actor, "read");
                    var members = table(tx, ManagedAccess.MEMBERS);
                    var channels = table(tx, ManagedAccess.CHANNELS);
                    if (op.equals("members")) {
                        var grants = new ArrayList<JsonNode>();
                        if (owner)
                            members.forEach(
                                    v -> grants.add(((ObjectNode) v.deepCopy()).without("grant")));
                        var connections = new ArrayList<JsonNode>();
                        channels.forEach(
                                v -> {
                                    if (owner || v.path("user").asText().equals(user))
                                        connections.add(v);
                                });
                        return Map.of("role", role, "members", grants, "channels", connections);
                    }
                    var lifecycle = tx.get("platform:lifecycle");
                    if (lifecycle != null
                            && !"active".equals(lifecycle.asText())
                            && !op.equals("revoke")
                            && !op.equals("disconnectChannel"))
                        throw new SecurityException("Session inactive");
                    var part = TurnAdmissions.commandPart(requestId);
                    String digest = DurableJson.hash(List.of(op, actor, payload));
                    var previous = tx.get(part);
                    if (previous != null) {
                        if (!digest.equals(previous.path("digest").asText())
                                || op.equals("connectChannel"))
                            throw new DurableException(
                                    DurableException.Code.CONFLICT, "Command already used");
                        return previous.required("result");
                    }
                    var result = (ObjectNode) DurableJson.value(Map.of("ok", true));
                    String secret = null;
                    switch (op) {
                        case "invite" -> {
                            String id = target.required("user").asText(),
                                    kind = text(payload, "role");
                            if (id.equals(user)
                                    || !List.of("viewer", "contributor", "approver").contains(kind))
                                throw new IllegalArgumentException("Invalid member or role");
                            if (!members.has(id) && members.size() >= 100)
                                throw new IllegalArgumentException("Session member limit reached");
                            removeBindings(channels, id);
                            members.set(
                                    id,
                                    DurableJson.value(
                                            Map.of(
                                                    "user",
                                                    id,
                                                    "username",
                                                    target.required("username"),
                                                    "role",
                                                    kind,
                                                    "grant",
                                                    UUID.randomUUID().toString(),
                                                    "expiresAt",
                                                    expiry(payload, tx.now()))));
                            ManagedInbox.invite(tx, id, profile.session().key());
                            result.put("user", id);
                        }
                        case "revoke" -> {
                            String id = text(payload, "user");
                            if (members.remove(id) == null)
                                throw new IllegalArgumentException("Unknown member");
                            ManagedInbox.remove(tx, id, profile.session().key());
                            removeBindings(channels, id);
                        }
                        case "connectChannel" -> {
                            String channel = text(payload, "channel"),
                                    subject = text(payload, "subject");
                            if (!channel.matches("[a-z][a-z0-9_-]{0,39}"))
                                throw new IllegalArgumentException("Invalid channel");
                            if (channels.size() >= 100)
                                throw new IllegalArgumentException("Session channel limit reached");
                            long until = expiry(payload, tx.now());
                            if (!owner)
                                until =
                                        Math.min(
                                                until,
                                                members.required(user)
                                                        .required("expiresAt")
                                                        .asLong());
                            String id = UUID.randomUUID().toString();
                            secret = "channel_" + UUID.randomUUID() + UUID.randomUUID();
                            channels.set(
                                    DurableJson.hash(secret),
                                    DurableJson.value(
                                            Map.of(
                                                    "id",
                                                    id,
                                                    "user",
                                                    user,
                                                    "source",
                                                    Map.of("channel", channel, "subject", subject),
                                                    "expiresAt",
                                                    until)));
                            result.put("id", id).put("expiresAt", until);
                        }
                        case "disconnectChannel" -> {
                            String id = text(payload, "id");
                            var it = channels.fields();
                            boolean found = false;
                            while (it.hasNext()) {
                                var row = it.next().getValue();
                                if (id.equals(row.path("id").asText())
                                        && (owner || user.equals(row.path("user").asText()))) {
                                    it.remove();
                                    found = true;
                                    break;
                                }
                            }
                            if (!found) throw new SecurityException("Unknown channel");
                        }
                        default ->
                                throw new IllegalArgumentException("Unknown membership operation");
                    }
                    tx.put(ManagedAccess.MEMBERS, members);
                    tx.put(ManagedAccess.CHANNELS, channels);
                    tx.put(
                            part,
                            DurableJson.value(
                                    Map.of(
                                            "digest",
                                            digest,
                                            "operation",
                                            op,
                                            "actor",
                                            actor,
                                            "result",
                                            result)));
                    // The token is generated once and never enters the command log.
                    return secret == null ? result : result.deepCopy().put("token", secret);
                });
    }

    private static String text(JsonNode payload, String key) {
        return DurableJson.text(payload.path(key).asText("").trim(), key);
    }
}
