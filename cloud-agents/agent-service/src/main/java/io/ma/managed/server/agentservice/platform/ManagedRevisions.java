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
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;

/** Materialize the execution bundle before the first Session. Only a release
 * reference and renewable grants cross the broker. */
final class ManagedRevisions {
    static final String QUEUE = "platform-revisions";
    private final RecordStore records;
    private final ManagedProfileStore profiles;
    private final ManagedDefinitions definitions;
    private final ManagedControlPlane control;
    private final PlatformDirectory directory;

    ManagedRevisions(
            RecordStore records,
            ManagedProfileStore profiles,
            ManagedDefinitions definitions,
            ManagedControlPlane control) {
        this.records = records;
        this.profiles = profiles;
        this.definitions = definitions;
        this.control = control;
        this.directory = new PlatformDirectory(records);
    }

    // A release may arrive before catalog activation. Retry independently of user
    // access updates and always check the generation before publishing a pointer.
    void notifyRelease(JsonNode changes) {
        if (!changes.isArray()) throw new IllegalArgumentException("Invalid release hints");
        for (var change : changes)
            if (!"release".equals(change.path("payload").path("kind").asText()))
                throw new SecurityException("Expected release only");
        directory.apply(changes);
    }

    void catchUp() {
        long after = 0;
        while (true) {
            var page = control.heads(after);
            notifyRelease(page);
            if (page.size() < 100) return;
            long next = page.get(page.size() - 1).required("payload").required("revision").asLong();
            if (next <= after) throw new IllegalStateException("Release cursor did not advance");
            after = next;
        }
    }

    void reconcile() {
        for (var work : records.ready(QUEUE, 12)) {
            var fact = work.value();
            try {
                var result = control.published(fact, false, false);
                publish(work, result, "private", false);
                if (result.path("personal").asBoolean()) {
                    boolean team = result.path("teamManifest").asBoolean();
                    publish(work, control.published(fact, true, false), "shared", !team);
                    if (team) publish(work, control.published(fact, true, true), "team", true);
                }
            } catch (RuntimeException failure) {
                System.getLogger(getClass().getName())
                        .log(
                                System.Logger.Level.WARNING,
                                "Agent release pending "
                                        + fact.path("agent").asText()
                                        + ": "
                                        + failure.getClass().getSimpleName());
                records.transaction(
                        work.scope(),
                        tx -> {
                            if (current(tx, work))
                                tx.schedule(QUEUE, work.workId(), tx.now() + 15000, fact);
                            return null;
                        });
            }
        }
    }

    private boolean current(RecordStore.Transaction tx, RecordStore.Work work) {
        var head = tx.get(work.workId());
        return head != null
                && head.path("revision").asLong() == work.value().path("revision").asLong();
    }

    private void publish(RecordStore.Work work, JsonNode result, String mode, boolean last) {
        String agent = work.value().required("agent").asText();
        String owner = work.value().required("owner").asText();
        int version = work.value().required("version").asInt();
        if (!result.path("principal").asText().equals("platform-user:" + owner)
                || !agent.equals(result.path("view").path("agentId").asText())
                || version != result.path("view").path("agentVersion").asInt())
            throw new SecurityException("Revision identity mismatch");
        String digest = freeze(result);
        records.transaction(
                work.scope(),
                tx -> {
                    if (current(tx, work)) {
                        var ref =
                                DurableJson.value(
                                        Map.of(
                                                "digest",
                                                digest,
                                                "revision",
                                                work.value().required("revision"),
                                                "version",
                                                version));
                        tx.put(pointer(owner, agent, mode, 0), ref);
                        tx.put(pointer(owner, agent, mode, version), ref);
                        if (last || !result.path("personal").asBoolean())
                            tx.schedule(QUEUE, work.workId(), -1, null);
                    }
                    return null;
                });
    }

    static String pointer(String user, String agent, String mode, int version) {
        return "published:" + DurableJson.hash(List.of(user, agent, mode, version));
    }

    private String freeze(JsonNode result) {
        var policy = result.required("policy");
        if (!policy.path("revision_policy").asBoolean()
                || !policy.path("scope_id").asText().matches("[a-f0-9]{64}"))
            throw new SecurityException("Invalid revision policy");
        var profile =
                definitions.freeze(
                        policy.required("tenant").asText(),
                        policy.required("namespace").asText(),
                        "template-" + policy.required("scope_id").asText(),
                        result.required("resolved"));
        if (!profile.resolved()
                        .path("session")
                        .path("agentId")
                        .asText()
                        .equals(result.path("view").path("agentId").asText())
                || profile.resolved().path("session").path("agentVersion").asInt()
                        != result.path("view").path("agentVersion").asInt())
            throw new SecurityException("Revision material differs from the selected target");
        return profiles.saveRevision(
                DurableJson.value(
                        Map.of(
                                "profile",
                                profile,
                                "policy",
                                policy,
                                "view",
                                result.required("view"),
                                "principal",
                                result.required("principal"))));
    }

    // Private mounts, device selection and request-specific overrides need their
    // own grant. They must never silently fall back to the default binding.
    String select(JsonNode body, HttpHeaders headers, JsonNode actor) {
        if (body.hasNonNull("target") && body.hasNonNull("agent"))
            throw new IllegalArgumentException("Choose one Agent target");
        var target = body.hasNonNull("target") ? body.get("target") : body.required("agent");
        if (target.hasNonNull("version")
                && (!target.get("version").isIntegralNumber()
                        || !target.get("version").canConvertToInt()
                        || target.get("version").asInt() < 0))
            throw new IllegalArgumentException("Invalid Agent version");
        for (String field : List.of("collaborative", "teamwork"))
            if (body.hasNonNull(field) && !body.get(field).isBoolean())
                throw new IllegalArgumentException("Invalid collaboration options");
        String id = target.isTextual() ? target.asText() : target.required("id").asText();
        int version = target.path("version").asInt();
        String user = actor.path("user").asText();
        boolean shared = body.path("collaborative").asBoolean();
        boolean team = body.path("teamwork").asBoolean();
        if (team && !shared) throw new IllegalArgumentException("Teamwork requires collaboration");
        ObjectNode options =
                ((ObjectNode) body.deepCopy())
                        .without(List.of("title", "agent", "target", "collaborative", "teamwork"));
        if (!shared) options.remove("metadata");
        if (options.isEmpty()
                && actor.path("key_hash").asText().isEmpty()
                && target.path("type").asText("agent").equals("agent")
                && !target.has("revisionId")
                && version >= 0) {
            var pointer = pointer(user, id, team ? "team" : shared ? "shared" : "private", version);
            var digest = directory.select(user, id, version, pointer);
            if (digest != null) return digest;
        }
        var spec = (ObjectNode) body.deepCopy();
        spec.remove("title");
        if (!shared) spec.remove("metadata");
        return freeze(control.resolveRevision(spec, headers));
    }

    JsonNode policy(JsonNode document) {
        var base = document.required("policy");
        var current =
                records.snapshot(
                        ManagedAccess.DIRECTORY, tx -> ManagedProfileStore.currentPolicy(tx, base));
        if (current.path("valid_until").asLong() > System.currentTimeMillis()) return current;
        var renewed = control.revisionPolicy(base.required("scope_id").asText());
        if (!renewed.path("scope_id").equals(base.path("scope_id")))
            throw new SecurityException("Policy scope changed");
        return renewed;
    }
}
