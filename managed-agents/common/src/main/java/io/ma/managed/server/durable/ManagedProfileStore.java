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
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Stores immutable configuration and the controls used by the primary Thread. */
public final class ManagedProfileStore {
    public static final String PROFILE = "platform:profile";
    public static final String POLICY = "platform:policy";
    public static final String TOOLS = "platform:tools";
    private final RecordStore records;
    private final VaultCrypto crypto;

    public ManagedProfileStore(RecordStore records, VaultCrypto crypto) {
        this.records = Objects.requireNonNull(records);
        this.crypto = Objects.requireNonNull(crypto);
    }

    public static ThreadKey primaryThread(SessionKey session) {
        return new ThreadKey(session, "main");
    }

    /** Reusable, immutable execution material. This never enters the Session registry. */
    public String saveRevision(JsonNode document) {
        String digest = DurableJson.hash(document);
        String sealed = crypto.encrypt(document.toString());
        records.transaction(
                "platform-revision:" + digest,
                tx -> {
                    if (tx.get("") == null) tx.put("", DurableJson.value(sealed));
                    return null;
                });
        return digest;
    }

    public JsonNode revision(String digest) {
        var value = records.snapshot("platform-revision:" + digest, tx -> tx.get(""));
        if (value == null)
            throw new DurableException(DurableException.Code.UNAVAILABLE, "Revision missing");
        var document = DurableJson.parse(crypto.decrypt(value.asText()));
        if (!digest.equals(DurableJson.hash(document)))
            throw new SecurityException("Revision digest mismatch");
        return document;
    }

    /** No Run is admitted until both frozen configuration and initial policy are durable. */
    public ManagedProfile admit(ManagedProfile profile, JsonNode policy) {
        if (policy == null || !policy.isObject())
            throw new IllegalArgumentException("Policy required");
        String digest = DurableJson.hash(profile);
        String sealed = crypto.encrypt(DurableJson.value(profile).toString());
        records.transaction(
                profile.session().key().storageKey(),
                tx -> {
                    var current = tx.get(PROFILE);
                    if (current != null) {
                        if (!digest.equals(current.path("digest").asText()))
                            throw new DurableException(
                                    DurableException.Code.CONFLICT,
                                    "Frozen Session configuration changed");
                    } else {
                        tx.put(
                                PROFILE,
                                DurableJson.value(Map.of("digest", digest, "sealed", sealed)));
                        var execution =
                                tx.scope(primaryThread(profile.session().key()).storageKey());
                        execution.put(POLICY, policy);
                        var permissions = new LinkedHashMap<String, Object>();
                        profile.tools()
                                .forEach(
                                        (name, tool) ->
                                                permissions.put(
                                                        name,
                                                        Map.of(
                                                                "kind",
                                                                tool.kind().name(),
                                                                "permission",
                                                                tool.permission().name(),
                                                                "route",
                                                                tool.route(),
                                                                "binding",
                                                                tool.binding(
                                                                                profile.binding()
                                                                                        .definitionVersion(),
                                                                                tool.route())
                                                                        .digest())));
                        execution.put(TOOLS, DurableJson.value(permissions));
                    }
                    return null;
                });
        records.transaction(
                "platform-session:" + profile.session().key().sessionId(),
                tx -> {
                    var previous = tx.get("");
                    var identity = DurableJson.value(profile.session().key());
                    if (previous != null && !previous.equals(identity))
                        throw new DurableException(
                                DurableException.Code.CONFLICT,
                                "Session identifier already registered");
                    tx.put("", identity);
                    return null;
                });
        return get(profile.session().key());
    }

    public SessionKey key(String id) {
        var value = records.snapshot("platform-session:" + id, tx -> tx.get(""));
        if (value == null)
            throw new DurableException(DurableException.Code.NOT_FOUND, "Session not found");
        return DurableJson.convert(value, SessionKey.class);
    }

    public List<SessionKey> sessions(String after, int limit) {
        return records.keys("platform-session:", after, limit).stream()
                .map(
                        key ->
                                records.snapshot(
                                        key,
                                        tx -> DurableJson.convert(tx.get(""), SessionKey.class)))
                .toList();
    }

    public ManagedProfile get(SessionKey session) {
        return profile(session, records.snapshot(session.storageKey(), tx -> tx.get(PROFILE)));
    }

    /** Captures the immutable profile and its delegation status from one Session snapshot. */
    public SubmissionProfile submissionProfile(SessionKey session) {
        var data =
                records.snapshot(
                        session.storageKey(),
                        tx -> {
                            tx.prefetch(List.of(PROFILE, "platform:parent"));
                            return new SubmissionParts(
                                    tx.get(PROFILE), tx.get("platform:parent") != null);
                        });
        return new SubmissionProfile(profile(session, data.value()), data.child());
    }

    public record SubmissionProfile(ManagedProfile profile, boolean child) {}

    private record SubmissionParts(JsonNode value, boolean child) {}

    private ManagedProfile profile(SessionKey session, JsonNode value) {
        if (value == null)
            throw new DurableException(
                    DurableException.Code.NOT_FOUND, "Managed Session not admitted");
        var profile =
                DurableJson.convert(
                        DurableJson.parse(crypto.decrypt(value.required("sealed").asText())),
                        ManagedProfile.class);
        if (!session.equals(profile.session().key())
                || !DurableJson.hash(profile).equals(value.path("digest").asText()))
            throw new DurableException(
                    DurableException.Code.INVALID, "Sealed Session configuration differs");
        return profile;
    }

    // Release, data mounts and tool definitions are immutable; MQ only replaces
    // the authorization fields shared by equivalent scopes.
    public static JsonNode currentPolicy(RecordStore.Transaction tx) {
        var base = tx.get(POLICY);
        return currentPolicy(tx, base);
    }

    public static JsonNode currentPolicy(RecordStore.Transaction tx, JsonNode base) {
        if (base == null || !base.has("scope_id")) return base;
        var fact =
                tx.scope(ManagedAccess.DIRECTORY)
                        .get("policy:" + base.required("scope_id").asText());
        if (fact == null || fact.path("issued_at").asLong() <= base.path("issued_at").asLong())
            return base;
        if (!base.path("tenant").equals(fact.path("tenant"))
                || !base.path("namespace").equals(fact.path("namespace")))
            throw new SecurityException("Policy scope mismatch");
        var merged = (ObjectNode) base.deepCopy();
        for (String field :
                List.of(
                        "enabled",
                        "humans",
                        "credentials",
                        "issued_at",
                        "valid_until",
                        "execution_until")) {
            if (fact.has(field)) merged.set(field, fact.get(field));
            else merged.remove(field);
        }
        return merged;
    }

    public JsonNode policy(SessionKey session) {
        return records.snapshot(
                primaryThread(session).storageKey(),
                tx -> {
                    var value = currentPolicy(tx);
                    if (value == null)
                        throw new DurableException(
                                DurableException.Code.NOT_FOUND, "Managed Session not admitted");
                    return DurableJson.copy(value);
                });
    }

    public void policy(SessionKey session, String expectedDigest, JsonNode policy) {
        if (policy == null || !policy.isObject())
            throw new IllegalArgumentException("Policy required");
        records.transaction(
                primaryThread(session).storageKey(),
                tx -> {
                    var previous = currentPolicy(tx);
                    if (previous == null || !DurableJson.hash(previous).equals(expectedDigest))
                        throw new DurableException(
                                DurableException.Code.CONFLICT, "Session policy changed");
                    tx.put(POLICY, policy);
                    return null;
                });
    }
}
