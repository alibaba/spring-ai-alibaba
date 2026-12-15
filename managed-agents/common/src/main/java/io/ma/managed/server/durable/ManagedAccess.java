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
package io.ma.managed.server.durable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.RecordStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Map;

/** Evaluates a frozen original caller against the current control-plane policy projection. */
public final class ManagedAccess {
    private ManagedAccess() {}

    public static void authorize(
            String owner, JsonNode actor, JsonNode policy, String scope, long now) {
        if (!actor.path("user").isTextual()
                || actor.path("user").asText().isBlank()
                || !actor.path("key_hash").isTextual()
                || !actor.has("internal")
                || actor.path("internal").asBoolean(true))
            throw new SecurityException("Original caller required");
        if (!policy.path("enabled").asBoolean(false))
            throw new SecurityException("Session disabled");
        if (policy.path("valid_until").asLong() <= now)
            throw new DurableException(DurableException.Code.UNAVAILABLE, "Session policy expired");
        String user = actor.path("user").asText(), digest = actor.path("key_hash").asText();
        if (!digest.isEmpty()) {
            if (!owner.equals(user)) throw new SecurityException("Credential owner differs");
            for (var credential : policy.path("credentials")) {
                if (!MessageDigest.isEqual(
                        digest.getBytes(StandardCharsets.US_ASCII),
                        credential.path("hash").asText().getBytes(StandardCharsets.US_ASCII)))
                    continue;
                if (credential.hasNonNull("expiresAt")
                        && Instant.parse(credential.get("expiresAt").asText()).toEpochMilli()
                                <= now) throw new SecurityException("Credential expired");
                if (contains(credential.path("scopes"), scope)) return;
                throw new SecurityException("Credential scope denied");
            }
            throw new SecurityException("Credential revoked");
        }
        if (!contains(policy.path("humans").path(user), scope))
            throw new SecurityException("Caller scope denied");
    }

    public static final String ROOT = "platform:team-root";
    public static final String MEMBERS = "platform:participants";
    public static final String CHANNELS = "platform:channel-bindings";

    public static final String DIRECTORY = "platform:directory";
    private static final String PERMIT = "platform:execution-permit:";

    /** Commit once with the Run. Retrying a command never reissues execution authority. */
    public static void grant(
            RecordStore.Transaction tx, String turn, JsonNode policy, JsonNode admission) {
        if (!policy.has("execution_until")) return;
        tx.put(
                PERMIT + turn,
                DurableJson.value(
                        Map.of(
                                "scope",
                                policy.required("scope_id"),
                                "admission",
                                DurableJson.hash(admission),
                                "until",
                                policy.required("execution_until"))));
    }

    // The original principal, current grants, membership, credential expiry, lifecycle and
    // revocations still apply. Only the lifetime of interactive access is replaced.
    public static JsonNode executionPolicy(
            RecordStore.Transaction tx, String turn, JsonNode admission) {
        var permit = tx.get(PERMIT + turn);
        var policy = ManagedProfileStore.currentPolicy(tx);
        if (permit == null) return policy;
        if (!permit.required("scope").equals(policy.required("scope_id"))
                || !permit.required("admission").asText().equals(DurableJson.hash(admission)))
            throw new SecurityException("Execution permit does not match admission");
        long until =
                Math.max(
                        permit.required("until").asLong(), policy.path("execution_until").asLong());
        return ((ObjectNode) policy.deepCopy()).put("valid_until", until);
    }

    /** Session grants live beside the admission. Never use a cached role at dispatch. */
    public static String authorize(
            RecordStore.Transaction tx,
            String owner,
            JsonNode actor,
            JsonNode policy,
            String scope) {
        long now = tx.now();
        checkAccount(tx, actor.path("user").asText());
        if (policy.path("collaborative").asBoolean()) checkAccount(tx, owner);
        if (!policy.path("collaborative").asBoolean()) {
            authorize(owner, actor, policy, scope, now);
            return "owner";
        }
        // A delegated Turn always checks the current root grant. Never copy membership.
        var root = tx.get(ROOT);
        if (root != null) {
            tx = tx.scope(root.asText());
            var current = ManagedProfileStore.currentPolicy(tx);
            if (!current.path("scope_id").equals(policy.path("scope_id")))
                throw new SecurityException("Root policy changed");
            policy =
                    ((ObjectNode) current.deepCopy())
                            .put(
                                    "valid_until",
                                    Math.min(
                                            policy.path("valid_until").asLong(),
                                            current.path("execution_until")
                                                    .asLong(current.path("valid_until").asLong())));
            var lifecycle = tx.get("platform:lifecycle");
            if (lifecycle != null && !"active".equals(lifecycle.asText()))
                throw new SecurityException("Root closed");
        }
        String user = actor.path("user").asText();
        if (actor.path("internal").asBoolean(true)
                || !actor.path("key_hash").asText("invalid").isEmpty()
                || user.isBlank())
            throw new SecurityException("Shared session requires an authenticated participant");
        if (actor.has("connection")) {
            var bindings = tx.get(CHANNELS);
            var entry = bindings == null ? null : bindings.get(actor.path("connection").asText());
            if (entry == null
                    || !entry.path("user").asText().equals(user)
                    || entry.path("expiresAt").asLong() <= now)
                throw new SecurityException("Channel unavailable");
            if (!"read".equals(scope) && !"invoke".equals(scope) && !"approve".equals(scope))
                throw new SecurityException("Channel scope denied");
        }
        if (owner.equals(user)) {
            authorize(owner, actor, policy, scope, now);
            return "owner";
        }
        var members = tx.get(MEMBERS);
        var member = members == null ? null : members.get(user);
        if (member == null
                || !user.equals(member.path("user").asText())
                || member.path("grant").asText("").isBlank()
                || member.path("expiresAt").asLong() <= now
                || !member.path("grant").equals(actor.path("grant")))
            throw new SecurityException("Membership expired or revoked");
        String role = member.path("role").asText();
        if (!"read".equals(scope)
                && !("invoke".equals(scope) && role.equals("contributor"))
                && !("approve".equals(scope) && role.equals("approver")))
            throw new SecurityException("Participant scope denied");
        // A participant cannot exercise more authority than the owner.
        if (!policy.path("enabled").asBoolean()
                || policy.path("valid_until").asLong() <= now
                || !contains(policy.path("humans").path(owner), scope))
            throw new SecurityException("Session unavailable");
        return role;
    }

    public static void checkAccount(RecordStore.Transaction tx, String user) {
        var account = tx.scope(DIRECTORY).get("account:" + user);
        if (account != null && account.path("disabled").asBoolean())
            throw new SecurityException("Account disabled");
    }

    private static boolean contains(JsonNode values, String target) {
        if (!values.isArray()) return false;
        for (var value : values) if (target.equals(value.asText())) return true;
        return false;
    }
}
