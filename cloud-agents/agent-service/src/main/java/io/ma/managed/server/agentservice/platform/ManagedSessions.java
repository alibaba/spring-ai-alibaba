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
import io.agentscope.durable.DurableTypes.CommandReceipt;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedProfileStore.SubmissionProfile;
import io.ma.managed.server.durable.ManagedStageTiming;
import io.ma.managed.server.web.auth.JwtService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ResponseStatusException;

/** Platform policy, lifecycle and resource admission composed over the Durable Session API. */
public final class ManagedSessions {
    private final AgentExecution runtime;
    private final RecordStore records;
    final ManagedTeamWork team;
    private final ManagedProfileStore profiles;
    private final TurnAdmissions admissions;
    private final ManagedDefinitions definitions;
    final ManagedRevisions revisions;
    private final ManagedControlPlane control;
    private final JwtService jwt;
    private final ManagedResources resources;
    private final SessionSharing sharing;
    private final ManagedTasks tasks;
    private final ManagedTriggers triggers;
    private final ManagedInbox inbox;
    private final ManagedDeliveries deliveries;

    public ManagedSessions(
            AgentExecution runtime,
            RecordStore records,
            ManagedProfileStore profiles,
            TurnAdmissions admissions,
            ManagedDefinitions definitions,
            ManagedControlPlane control,
            JwtService jwt,
            ObjectStore objects) {
        this.runtime = runtime;
        this.records = records;
        this.profiles = profiles;
        this.admissions = admissions;
        this.definitions = definitions;
        this.revisions = new ManagedRevisions(records, profiles, definitions, control);
        this.control = control;
        this.jwt = jwt;
        this.resources = new ManagedResources(records, objects);
        this.sharing = new SessionSharing(records, control);
        tasks = new ManagedTasks(runtime, records);
        team = new ManagedTeamWork(records, control, profiles, tasks);
        triggers = new ManagedTriggers(this, tasks, records, control);
        inbox = new ManagedInbox(records, this, tasks, profiles);
        deliveries = new ManagedDeliveries(records, runtime);
    }

    Object device(String id, HttpHeaders headers, JsonNode input) {
        var bearer = headers.getFirst(HttpHeaders.AUTHORIZATION);
        if (bearer == null || !bearer.matches("Bearer hands_[0-9a-f]{64}") || !input.isObject())
            throw new SecurityException("Paired device credential required");
        var lookup = requestProfile(profiles.key(id), "device");
        var profile = lookup.profile();
        if (profile.collaborative()
                || lookup.child()
                || !profile.resolved().path("personalExecution").asBoolean())
            throw new SecurityException("Private root session required");
        var digest = ObjectStore.digest(bearer.substring(7).getBytes(StandardCharsets.UTF_8));
        var device = control.verifyExecutionDevice(profile.owner(), digest);
        var command = (ObjectNode) input.deepCopy();
        command.put("deviceId", device);
        return runtime.request(profile.session().key(), "device", command, device);
    }

    public Object create(JsonNode body, HttpHeaders headers, String requestId) {
        if (!body.isObject()
                || body.hasNonNull("title") && !body.get("title").isTextual()
                || body.hasNonNull("metadata") && !body.get("metadata").isObject())
            throw new IllegalArgumentException("Invalid Session options");
        for (var entry : body.path("metadata"))
            if (!entry.isTextual())
                throw new IllegalArgumentException("Metadata must contain strings");
        String credential = headers.getFirst("X-API-Key");
        boolean keyAuth = credential != null && !credential.isBlank();
        String keyHash =
                keyAuth ? ObjectStore.digest(credential.getBytes(StandardCharsets.UTF_8)) : "";
        String user = keyAuth ? "" : login(headers);
        var actor =
                (ObjectNode)
                        DurableJson.value(
                                Map.of("user", user, "key_hash", keyHash, "internal", false));
        String tenant = headers.getFirst("X-Managed-Agents-Tenant");
        String namespace = headers.getFirst("X-Managed-Agents-Namespace");
        String receipt =
                "platform-create:"
                        + DurableJson.hash(
                                List.of(
                                        tenant == null ? "" : tenant,
                                        namespace == null ? "" : namespace,
                                        user,
                                        keyHash,
                                        requestId));
        String input = DurableJson.hash(body);
        var prior = records.snapshot(receipt, tx -> tx.get(""));
        if (prior != null && !input.equals(prior.path("input").asText())) throw conflict();
        String digest =
                prior == null
                        ? revisions.select(body, headers, actor)
                        : prior.required("revision").asText();
        var document = profiles.revision(digest);
        var template = DurableJson.convert(document.required("profile"), ManagedProfile.class);
        if (tenant != null && !tenant.equals(template.tenant())
                || namespace != null && !namespace.equals(template.namespace()))
            throw new SecurityException("Session scope differs");
        if (keyAuth)
            actor.put("user", document.required("policy").required("credential_owner").asText());
        else if (!document.path("principal").asText().equals("platform-user:" + user))
            throw new SecurityException("Revision principal differs");
        var permissions = revisions.policy(document);
        ManagedAccess.authorize(
                template.owner(), actor, permissions, "invoke", System.currentTimeMillis());
        // A retry, even across a rollout or process failure, uses the same immutable
        // revision, Session identity and creation time.
        var binding =
                records.transaction(
                        receipt,
                        tx -> {
                            var chosen = tx.get("");
                            if (chosen != null) {
                                if (!input.equals(chosen.path("input").asText())) throw conflict();
                                return chosen;
                            }
                            ManagedAccess.authorize(
                                    template.owner(),
                                    actor,
                                    ManagedProfileStore.currentPolicy(tx, permissions),
                                    "invoke",
                                    tx.now());
                            runtime.checkNewSession(template);
                            var first =
                                    DurableJson.value(
                                            Map.of(
                                                    "input",
                                                    input,
                                                    "revision",
                                                    digest,
                                                    "id",
                                                    UUID.randomUUID().toString(),
                                                    "created",
                                                    tx.now()));
                            tx.put("", first);
                            return first;
                        });
        if (!digest.equals(binding.required("revision").asText()))
            return create(body, headers, requestId);
        String id = binding.required("id").asText();
        var key = ManagedProfile.key(template.tenant(), template.namespace(), id);
        if (records.snapshot(key.storageKey(), tx -> tx.get("platform:createdAt") != null))
            return authorizedView(key, headers);
        long created = binding.required("created").asLong();
        var resolved = (ObjectNode) template.resolved().deepCopy();
        ((ObjectNode) resolved.required("session"))
                .put("id", id)
                .put("createdAt", created)
                .put("updatedAt", created);
        var profile =
                new ManagedProfile(
                        ManagedProfile.specification(
                                key,
                                template.binding().definitionVersion(),
                                template.binding().stateVersion()),
                        template.tenant(),
                        template.namespace(),
                        template.owner(),
                        resolved,
                        template.model(),
                        template.tools());
        var resource = (ObjectNode) document.required("view").deepCopy();
        resource.put("id", id)
                .put("status", "active")
                .put("createdAt", Instant.ofEpochMilli(created).toString())
                .put("updatedAt", Instant.ofEpochMilli(created).toString());
        return installSession(
                profile,
                permissions,
                resource,
                ((ObjectNode) body.deepCopy()).retain("title", "metadata"),
                document.required("principal").asText(),
                created);
    }

    private static DurableException conflict() {
        return new DurableException(
                DurableException.Code.CONFLICT,
                "Idempotency key used for different Session options");
    }

    private String login(HttpHeaders headers) {
        String bearer = headers.getFirst("Authorization");
        if (bearer == null
                || !bearer.startsWith("Bearer ")
                || bearer.startsWith(SessionSharing.PREFIX))
            throw new SecurityException("User login required");
        String user;
        try {
            user = jwt.extractUserId(jwt.parse(bearer.substring(7)));
        } catch (RuntimeException invalid) {
            throw new SecurityException("Invalid login");
        }
        control.account("userId", user, bearer);
        return user;
    }

    // Platform-originated requests can arrive again before provisioning completes.
    // Fence the original target and retain its encrypted resource contract.
    JsonNode binding(JsonNode request) {
        var context = request.required("context");
        String tenant = context.required("tenant").asText();
        String id = UUID.fromString(context.required("sessionId").asText()).toString();
        var candidate = request.path("binding");
        boolean create = !candidate.isNull() && !candidate.isMissingNode();
        if (create
                && (!tenant.equals(candidate.path("tenant").asText())
                        || !id.equals(candidate.path("id").asText())
                        || !"dataplane".equals(candidate.path("runtimeOwner").asText())
                        || !candidate.path("contract").isObject()))
            throw new SecurityException("Invalid binding");
        String scope = "platform-binding:" + id;
        var digest = create ? profiles.saveRevision(candidate) : null;
        var ref =
                records.transaction(
                        scope,
                        tx -> {
                            var prior = tx.get("");
                            if (create) {
                                if (prior != null
                                        || tx.scope("platform-session:" + id).get("") != null)
                                    throw new DurableException(
                                            DurableException.Code.CONFLICT,
                                            "Session already bound");
                                prior = DurableJson.value(digest);
                                tx.put("", prior);
                            }
                            return prior;
                        });
        if (ref == null)
            throw new DurableException(DurableException.Code.NOT_FOUND, "Missing binding");
        var value = (ObjectNode) profiles.revision(ref.asText());
        if (!tenant.equals(value.required("tenant").asText()))
            throw new SecurityException("Binding tenant differs");
        var key = ManagedProfile.key(tenant, value.required("namespace").asText(), id);
        var state =
                records.snapshot(
                        ManagedProfileStore.primaryThread(key).storageKey(),
                        tx -> tx.get("platform:lifecycle"));
        if (state != null) value.put("status", state.asText());
        return value;
    }

    public Object provision(
            String tenant,
            String namespace,
            String id,
            JsonNode resolved,
            JsonNode policy,
            JsonNode actor,
            JsonNode publicView) {

        if (!tenant.equals(policy.path("tenant").asText())
                || !namespace.equals(policy.path("namespace").asText())
                || !policy.path("scope_id").asText().matches("[a-f0-9]{64}"))
            throw new SecurityException("Resource policy scope differs");
        ManagedProfile profile;
        try {
            profile = profiles.get(ManagedProfile.key(tenant, namespace, id));
        } catch (DurableException missing) {
            if (missing.code() != DurableException.Code.NOT_FOUND) throw missing;
            profile = definitions.freeze(tenant, namespace, id, resolved);
            runtime.checkNewSession(profile);
        }
        if (!profile.owner().equals(resolved.required("session").required("ownerId").asText()))
            throw new SecurityException("Resource owner differs");
        ManagedAccess.authorize(
                profile.owner(), actor, policy, "invoke", System.currentTimeMillis());
        return installSession(
                profile,
                policy,
                publicView,
                null,
                policy.path("principal").asText("platform-user:" + profile.owner()),
                0);
    }

    private Object installSession(
            ManagedProfile profile,
            JsonNode policy,
            JsonNode publicView,
            JsonNode initialMetadata,
            String principal,
            long created) {
        var admittedProfile = profiles.admit(profile, policy);
        var key = profile.session().key();
        runtime.bind(admittedProfile);
        records.transaction(
                key.storageKey(),
                tx -> {
                    if (tx.get("platform:view") == null) tx.put("platform:view", publicView);
                    if (tx.get("platform:createdAt") == null) {
                        tx.put(
                                "platform:createdAt",
                                DurableJson.value(created == 0 ? tx.now() : created));
                        tx.put("platform:principal", DurableJson.value(principal));
                        if (initialMetadata != null && !initialMetadata.isEmpty())
                            tx.put("platform:metadata", initialMetadata);
                        SessionIndex.register(tx, profile, principal);
                    }
                    ManagedInbox.register(tx, admittedProfile);
                    return null;
                });
        return view(key);
    }

    public Object list(HttpHeaders headers, String after, int limit) {
        return list(headers, after, limit, false);
    }

    Object list(HttpHeaders headers, String after, int limit, boolean summary) {
        if (limit < 1 || limit > 100)
            throw new IllegalArgumentException("Page limit must be 1..100");
        var keys = profiles.sessions(after == null ? "" : after, limit);
        var rows = new ArrayList<Object>();
        for (var key : keys) {
            try {
                if (!key.sessionId().startsWith("child-"))
                    rows.add(summary ? summary(key, headers) : authorizedView(key, headers));
            } catch (SecurityException denied) {
                /* Per-Session visibility applies to each row. */
            } catch (DurableException missing) {
                if (missing.code() != DurableException.Code.NOT_FOUND) throw missing;
            }
        }
        var page = new LinkedHashMap<String, Object>();
        page.put("data", rows);
        page.put(
                "nextCursor",
                keys.size() == limit
                        ? "platform-session:" + keys.get(keys.size() - 1).sessionId()
                        : null);
        return page;
    }

    Object inbox(HttpHeaders headers, JsonNode options) {
        var bearer = headers.getFirst("Authorization");
        if (bearer == null
                || !bearer.startsWith("Bearer ")
                || bearer.startsWith(SessionSharing.PREFIX)
                || headers.containsHeader("X-API-Key"))
            throw new SecurityException("User login required");
        return inbox.handle(login(headers), headers, options);
    }

    public JsonNode actor(SessionKey session, HttpHeaders headers) {
        return actor(profiles.get(session), headers);
    }

    private JsonNode actor(ManagedProfile profile, HttpHeaders headers) {
        if (profile.collaborative()) {
            if (profile.session().key().sessionId().startsWith("child-"))
                throw new SecurityException("Use the team root");
            String bearer = headers.getFirst("Authorization");
            if (bearer == null
                    || !bearer.startsWith("Bearer ")
                    || headers.containsHeader("X-API-Key"))
                throw new SecurityException("Shared session login required");
            String tenant = headers.getFirst("X-Managed-Agents-Tenant");
            String namespace = headers.getFirst("X-Managed-Agents-Namespace");
            if (tenant != null && !profile.tenant().equals(tenant))
                throw new SecurityException("Session tenant differs");
            String user = "";
            if (!bearer.startsWith(SessionSharing.PREFIX)) {
                try {
                    user = jwt.extractUserId(jwt.parse(bearer.substring(7)));
                } catch (RuntimeException invalid) {
                    throw new SecurityException("Invalid caller token");
                }
                String personal =
                        "personal-"
                                + ObjectStore.digest(user.getBytes(StandardCharsets.UTF_8))
                                        .substring(0, 20);
                if (namespace != null && !namespace.equals(personal))
                    throw new SecurityException("Use your personal namespace");
            }
            return sharing.actor(profile, user, bearer);
        }
        for (var entry :
                Map.of(
                                "X-Managed-Agents-Tenant",
                                profile.tenant(),
                                "X-Managed-Agents-Namespace",
                                profile.namespace())
                        .entrySet())
            if (headers.getFirst(entry.getKey()) != null
                    && !entry.getValue().equals(headers.getFirst(entry.getKey())))
                throw new SecurityException("Session scope differs");
        String key = headers.getFirst("X-API-Key");
        if (key != null && !key.isBlank())
            return DurableJson.value(
                    Map.of(
                            "user",
                            profile.owner(),
                            "key_hash",
                            ObjectStore.digest(key.getBytes(StandardCharsets.UTF_8)),
                            "internal",
                            false));
        String bearer = headers.getFirst("Authorization");
        if (bearer == null || !bearer.startsWith("Bearer "))
            throw new SecurityException("Caller authentication required");
        String user;
        try {
            user = jwt.extractUserId(jwt.parse(bearer.substring(7)));
        } catch (RuntimeException invalid) {
            throw new SecurityException("Invalid caller token");
        }
        control.account("userId", user, bearer);
        return DurableJson.value(Map.of("user", user, "key_hash", "", "internal", false));
    }

    /** Only the authenticated connector may supply an already paired external identity. */
    Object directMessage(JsonNode message) {
        var context = message.required("context");
        var key = profiles.key(context.required("sessionId").asText());
        var profile = profiles.get(key);
        String user = context.required("user").asText();
        if (key.sessionId().startsWith("child-")
                || !profile.collaborative()
                        && (!profile.owner().equals(user)
                                || !profile.namespace()
                                        .equals(
                                                "personal-"
                                                        + ObjectStore.digest(
                                                                        user.getBytes(
                                                                                StandardCharsets
                                                                                        .UTF_8))
                                                                .substring(0, 20))))
            throw new SecurityException("Personal or shared root required");
        var actor = (ObjectNode) sharing.actor(profile, context.required("user").asText(), null);
        actor.set("source", context.required("source"));
        authorize(profile, actor, "read");
        var payload = message.required("payload");
        var operation = message.required("operation").asText();
        String command = context.required("commandId").asText();
        if (operation.equals("authorize")) return Map.of("ok", true);
        if (operation.equals("submit")) {
            var receipt =
                    (ObjectNode)
                            DurableJson.value(request(key, actor, operation, payload, command));
            return receipt.put("delivery", true);
        }
        if (List.of("respond", "claimDelivery", "ackDelivery").contains(operation))
            return request(key, actor, operation, payload, command);
        if (!operation.equals("observe"))
            throw new SecurityException("Unsupported channel command");
        String id = payload.path("runId").asText();
        if (id.isBlank()) {
            var turns = runtime.turns(key);
            if (turns.isEmpty()) return Map.of("empty", true);
            id = turns.get(turns.size() - 1).turnId();
        }
        return Map.of(
                "turn",
                publicTurn(runtime.turn(key, id)),
                "pending",
                visibleApprovals(profile, actor, "interactions", runtime.interactions(key, id)));
    }

    public SessionKey authorize(String id, HttpHeaders headers, String scope) {
        var key = profiles.key(id);
        var profile = profiles.get(key);
        authorize(profile, actor(profile, headers), scope);
        return key;
    }

    public Object request(
            String id, HttpHeaders headers, String operation, JsonNode payload, String requestId) {
        String identity = ManagedStageTiming.requestIdentity(requestId);
        SubmissionProfile lookup;
        try (var timing = ManagedStageTiming.start("service.profile", identity)) {
            lookup = requestProfile(profiles.key(id), operation);
        }
        JsonNode caller;
        try (var timing = ManagedStageTiming.start("service.authentication", identity)) {
            caller = actor(lookup.profile(), headers);
        }
        return request(lookup, caller, operation, payload, requestId);
    }

    public void authorize(SessionKey key, JsonNode actor, String scope) {
        authorize(profiles.get(key), actor, scope);
    }

    private JsonNode authorize(ManagedProfile profile, JsonNode actor, String scope) {
        var key = profile.session().key();
        var parent = records.snapshot(key.storageKey(), tx -> tx.get("platform:parent"));
        if (parent != null && !"read".equals(scope))
            throw new SecurityException("Child controls use the root Session");
        var policy = freshPolicy(key);
        String lifecycle =
                records.snapshot(
                        ManagedProfileStore.primaryThread(key).storageKey(),
                        tx ->
                                tx.get("platform:lifecycle") == null
                                        ? "active"
                                        : tx.get("platform:lifecycle").asText());
        if ("deleted".equals(lifecycle) && !"lifecycle".equals(scope))
            throw new DurableException(DurableException.Code.NOT_FOUND, "Session deleted");
        if (!List.of("read", "cancel", "lifecycle").contains(scope) && !"active".equals(lifecycle))
            throw new SecurityException("Session is archived");
        if (profile.collaborative()) {
            records.snapshot(
                    SessionSharing.scope(profile),
                    tx ->
                            SessionSharing.role(
                                    tx,
                                    profile,
                                    actor,
                                    "lifecycle".equals(scope) ? "interact" : scope));
            return policy;
        }
        ManagedAccess.authorize(
                profile.owner(),
                actor,
                policy,
                "lifecycle".equals(scope) ? "interact" : scope,
                System.currentTimeMillis());
        return policy;
    }

    // One authoritative read per equivalent scope. A fork or delegated child always
    // inherits the root's scope. Never overwrite the frozen resource configuration.
    void reconcilePolicies() {
        var scopes = new LinkedHashMap<String, JsonNode>();
        String after = "";
        while (!Thread.currentThread().isInterrupted()) {
            var page = profiles.sessions(after, 100);
            for (var key : page) {
                after = "platform-session:" + key.sessionId();
                try {
                    // Bootstrap legacy sessions and repair missing pushes. Live scopes
                    // renew from RocketMQ; a restart must not call the Control Plane per Session.
                    if (profiles.policy(key).path("valid_until").asLong()
                            < System.currentTimeMillis() + 600000) refresh(key, scopes);
                } catch (DurableException error) {
                    if (error.code() != DurableException.Code.NOT_FOUND) throw error;
                }
            }
            if (page.size() < 100) return;
        }
        throw new IllegalStateException("Policy refresh interrupted");
    }

    public JsonNode freshPolicy(SessionKey key) {
        return refresh(key, null);
    }

    private JsonNode refresh(SessionKey key, Map<String, JsonNode> scopes) {
        var current = profiles.policy(key);
        if (scopes == null && current.path("valid_until").asLong() > System.currentTimeMillis())
            return current;
        String scope = current.required("scope_id").asText();
        var cached = scopes == null ? null : scopes.get(scope);
        if (cached != null) return install(key, current, cached);
        var profile = profiles.get(key);
        var parent =
                records.snapshot(
                        key.storageKey(),
                        tx -> {
                            var root = tx.get("platform:policy-root");
                            return root == null ? tx.get("platform:parent") : root;
                        });
        var policyKey = parent == null ? key : DurableJson.convert(parent, SessionKey.class);
        JsonNode updated;
        try {
            updated =
                    parent == null
                            ? (current.path("revision_policy").asBoolean()
                                    ? control.revisionPolicy(scope)
                                    : control.policy(policyKey.sessionId(), profile.tenant()))
                            : refresh(policyKey, scopes);
        } catch (ResponseStatusException failure) {
            if (failure.getStatusCode().value() != 403 && failure.getStatusCode().value() != 404)
                throw failure;
            return install(
                    key,
                    current,
                    ((ObjectNode) current.deepCopy())
                            .put("enabled", false)
                            .put("valid_until", System.currentTimeMillis() + 60000));
        }
        if (!profile.tenant().equals(updated.path("tenant").asText())
                || !profile.namespace().equals(updated.path("namespace").asText())
                || !current.path("scope_id").equals(updated.path("scope_id")))
            throw new SecurityException("Policy scope changed");
        if (scopes != null) scopes.put(scope, updated);
        return install(key, current, updated);
    }

    private JsonNode install(SessionKey key, JsonNode current, JsonNode updated) {
        if (updated.path("issued_at").asLong() < current.path("issued_at").asLong()) return current;
        try {
            profiles.policy(key, DurableJson.hash(current), updated);
        } catch (DurableException conflict) {
            if (conflict.code() != DurableException.Code.CONFLICT) throw conflict;
        }
        return profiles.policy(key);
    }

    Object authorizedView(String id, HttpHeaders headers) {
        return authorizedView(profiles.key(id), headers);
    }

    Object authorizedView(String id, HttpHeaders headers, int windowSize) {
        if (windowSize < 1 || windowSize > 250)
            throw new IllegalArgumentException("windowSize must be 1..250");
        return authorizedView(profiles.key(id), headers, windowSize);
    }

    private Object authorizedView(SessionKey key, HttpHeaders headers) {
        return authorizedView(key, headers, null);
    }

    private Object authorizedView(SessionKey key, HttpHeaders headers, Integer windowSize) {
        var profile = profiles.get(key);
        var caller = actor(profile, headers);
        authorize(profile, caller, "read");
        if (!profile.collaborative())
            return visibleApprovals(profile, caller, "session", view(key, windowSize));
        var data = (ObjectNode) DurableJson.value(view(key, windowSize));
        records.snapshot(
                SessionSharing.scope(profile),
                tx -> {
                    data.put("role", SessionSharing.role(tx, profile, caller, "read"));
                    var runs = data.required("snapshot").required("runs");
                    var authors = data.putObject("authors");
                    var parts = new ArrayList<String>();
                    for (var run : runs)
                        parts.add(TurnAdmissions.RUN + run.required("runId").asText());
                    tx.prefetch(parts);
                    for (var run : runs) {
                        String id = run.required("runId").asText();
                        var record = tx.get(TurnAdmissions.RUN + id);
                        if (record != null) {
                            var initiator = record.path("actor");
                            var author =
                                    authors.putObject(id)
                                            .put("username", initiator.path("username").asText());
                            if (initiator.has("source"))
                                author.put(
                                        "channel",
                                        initiator.path("source").path("channel").asText());
                        }
                    }
                    return null;
                });
        return visibleApprovals(profile, caller, "session", data);
    }

    public Object view(SessionKey key) {
        return view(key, null);
    }

    // Listing chats must not fetch a complete Runtime snapshot per row.
    private Object summary(SessionKey key, HttpHeaders headers) {
        var profile = profiles.get(key);
        var caller = actor(profile, headers);
        authorize(profile, caller, "read");
        var data = details(key, profile);
        if (profile.collaborative()) {
            String role =
                    records.snapshot(
                            SessionSharing.scope(profile),
                            tx -> SessionSharing.role(tx, profile, caller, "read"));
            data.put("role", role);
        }
        return data;
    }

    private Map<String, Object> details(SessionKey key, ManagedProfile profile) {
        var details =
                records.snapshot(
                        key.storageKey(),
                        tx -> {
                            var view = new LinkedHashMap<String, Object>();
                            view.put(
                                    "resource",
                                    tx.get("platform:view") == null
                                            ? DurableJson.value(Map.of())
                                            : tx.get("platform:view"));
                            var lifecycle =
                                    tx.scope(ManagedProfileStore.primaryThread(key).storageKey())
                                            .get("platform:lifecycle");
                            view.put(
                                    "lifecycle", lifecycle == null ? "active" : lifecycle.asText());
                            view.put(
                                    "createdAt",
                                    tx.get("platform:createdAt") == null
                                            ? 0
                                            : tx.get("platform:createdAt").asLong());
                            view.put(
                                    "metadata",
                                    tx.get("platform:metadata") == null
                                            ? DurableJson.value(Map.of())
                                            : tx.get("platform:metadata"));
                            return view;
                        });
        if (profile.collaborative()) {
            details.put("collaborative", true);
            details.put("teamwork", profile.resolved().path("teamwork").asBoolean());
            details.put(
                    "resource",
                    Map.of(
                            "agentVersion",
                            profile.resolved().path("session").path("agentVersion").asInt()));
        }
        details.put("id", key.sessionId());
        details.put("tenant", profile.tenant());
        details.put("namespace", profile.namespace());
        if (profile.resolved().hasNonNull("personalDeviceId"))
            details.put("deviceId", profile.resolved().required("personalDeviceId").asText());
        details.put("definitionVersion", profile.binding().definitionVersion());
        details.put("agentId", profile.resolved().path("session").path("agentId").asText());
        return details;
    }

    private Object view(SessionKey key, Integer windowSize) {
        var profile = profiles.get(key);
        var snapshot =
                runtime.request(
                        key,
                        "snapshot",
                        DurableJson.value(
                                windowSize == null ? Map.of() : Map.of("windowSize", windowSize)),
                        "read");
        var details = details(key, profile);
        details.put("snapshot", snapshot);
        details.put("executionEngine", "agentrt.v1");
        details.put("executionResources", runtime.resources(profile));
        String agentId = profile.resolved().path("session").path("agentId").asText();
        var release = control.release(profile.owner(), agentId);
        if (release != null) details.put("latestAgentVersion", release.path("version").asInt());
        details.put(
                "environmentId", profile.resolved().path("session").path("environmentId").asText());
        return details;
    }

    public Object request(
            SessionKey key, JsonNode actor, String operation, JsonNode payload, String requestId) {
        return request(requestProfile(key, operation), actor, operation, payload, requestId);
    }

    private SubmissionProfile requestProfile(SessionKey key, String operation) {
        return "submit".equals(operation)
                ? profiles.submissionProfile(key)
                : new SubmissionProfile(profiles.get(key), false);
    }

    private Object request(
            SubmissionProfile lookup,
            JsonNode actor,
            String operation,
            JsonNode payload,
            String requestId) {
        var result = executeRequest(lookup, actor, operation, payload, requestId);
        return visibleApprovals(lookup.profile(), actor, operation, result);
    }

    // Read the caller's current grants, including on idempotent retries. Runtime
    // reads use a platform identity, which can have wider access than the user.
    private Object visibleApprovals(
            ManagedProfile profile, JsonNode actor, String operation, Object result) {
        return ApprovalVisibility.project(
                operation,
                result,
                action ->
                        records.snapshot(
                                SessionSharing.scope(profile),
                                tx -> {
                                    var lifecycle = tx.get("platform:lifecycle");
                                    if (lifecycle != null && !"active".equals(lifecycle.asText()))
                                        return false;
                                    try {
                                        SessionSharing.role(tx, profile, actor, action);
                                        return true;
                                    } catch (SecurityException denied) {
                                        return false;
                                    }
                                }));
    }

    private Object executeRequest(
            SubmissionProfile lookup,
            JsonNode actor,
            String operation,
            JsonNode payload,
            String requestId) {
        var profile = lookup.profile();
        var key = profile.session().key();
        if (List.of("deliveries", "claimDelivery", "ackDelivery", "retryDelivery")
                .contains(operation)) {
            authorize(profile, actor, "read");
            return deliveries.handle(profile, actor, operation, payload, requestId);
        }
        if (List.of("members", "invite", "revoke", "connectChannel", "disconnectChannel")
                .contains(operation)) {
            authorize(profile, actor, "read");
            return sharing.manage(profile, actor, operation, payload, requestId);
        }
        if (profile.collaborative()) {
            boolean teamAction =
                    profile.resolved().path("teamwork").asBoolean()
                            && List.of(
                                            "respondTask",
                                            "cancelTask",
                                            "steerTask",
                                            "teamAudit",
                                            "reconcileTask",
                                            "reauthorizeTask",
                                            "retryTask")
                                    .contains(operation);
            if (teamAction && actor.has("connection"))
                throw new SecurityException("Team controls require a signed-in user");
            if (!teamAction
                    && !List.of(
                                    "taskTree",
                                    "submit",
                                    "steer",
                                    "cancel",
                                    "respond",
                                    "receipt",
                                    "session",
                                    "snapshot",
                                    "history",
                                    "events",
                                    "runs",
                                    "run",
                                    "interactions",
                                    "capabilities",
                                    "usage",
                                    "lifecycle",
                                    "metadata")
                            .contains(operation))
                throw new SecurityException("Operation unavailable in shared sessions");
            if ("capabilities".equals(operation)) {
                authorize(profile, actor, "read");
                return records.snapshot(
                        SessionSharing.scope(profile),
                        tx -> {
                            String role = SessionSharing.role(tx, profile, actor, "read");
                            List<String> commands = new ArrayList<>();
                            if (role.equals("owner") || role.equals("contributor"))
                                commands.addAll(List.of("submit", "steer"));
                            if (role.equals("owner") || role.equals("approver"))
                                commands.add("respond");
                            if (role.equals("owner") && !actor.has("connection"))
                                commands.add("cancel");
                            if (profile.resolved().path("teamwork").asBoolean()
                                    && !actor.has("connection")) {
                                if (role.equals("owner") || role.equals("contributor"))
                                    commands.add("steerTask");
                                if (role.equals("owner") || role.equals("approver"))
                                    commands.addAll(
                                            List.of(
                                                    "respondTask",
                                                    "teamAudit",
                                                    "reauthorizeTask",
                                                    "reconcileTask"));
                                if (role.equals("owner"))
                                    commands.addAll(List.of("cancelTask", "retryTask"));
                            }
                            return Map.of(
                                    "commands",
                                    commands,
                                    "checkpoints",
                                    false,
                                    "restore",
                                    false,
                                    "fork",
                                    false,
                                    "files",
                                    false,
                                    "artifacts",
                                    false,
                                    "webhooks",
                                    false);
                        });
            }
        }
        if ("device".equals(operation))
            throw new SecurityException("Use the paired device endpoint");
        if ("configurePlacement".equals(operation)
                && (lookup.child() || !profile.resolved().path("personalExecution").asBoolean()))
            throw new SecurityException("Only a private root session can use personal devices");
        boolean signedInOwner =
                profile.owner().equals(actor.path("user").asText())
                        && !actor.has("connection")
                        && actor.path("key_hash").asText().isEmpty();
        if (OWNER_COMMANDS.contains(operation) && !signedInOwner)
            throw new SecurityException("Operation requires the signed-in owner");
        if (profile.collaborative()
                && payload.hasNonNull("threadId")
                && !"main".equals(payload.path("threadId").asText())
                && List.of("steer", "cancel", "respond").contains(operation))
            throw new SecurityException("Use team controls for child tasks");
        String scope =
                switch (operation) {
                    case "submit",
                            "steer",
                            "convertQueuedToSteer",
                            "pause",
                            "inject",
                            "resume",
                            "signal",
                            "editQueued",
                            "withdrawQueued",
                            "withdraw" ->
                            "invoke";
                    case "cancel", "cancelBatch", "cancelTask" -> "cancel";
                    case "respondTask", "reauthorizeTask", "reconcileTask" -> "approve";
                    case "retryTask" -> "invoke";
                    case "steerTask", "createTrigger", "fireTrigger", "disableTrigger" -> "invoke";
                    case "respond" -> "approve";
                    case "jobs" -> "read";
                    case "configurePlacement",
                            "importContext",
                            "evaluation",
                            "restore",
                            "fork",
                            "metadata",
                            "file.put",
                            "artifact.publish",
                            "artifact.delete",
                            "budget.set" ->
                            "interact";
                    case "lifecycle" -> "lifecycle";
                    default -> "read";
                };
        String identity = ManagedStageTiming.requestIdentity(requestId);
        if ("submit".equals(operation)) {
            authorize(profile, actor, "invoke");
            if (lookup.child()) throw new SecurityException("Child controls use the root Session");
            try (var timing = ManagedStageTiming.start("service.admit", identity)) {
                return admissions.submitCommand(
                        profile, requestId, payload, actor, this::freshPolicy);
            }
        }
        try (var timing = ManagedStageTiming.start("service.authorization", identity)) {
            authorize(profile, actor, scope);
        }
        if ("capabilities".equals(operation)) {
            var view = (ObjectNode) runtime.request(key, operation, payload, requestId).deepCopy();
            boolean interact = false;
            if (signedInOwner && !lookup.child()) {
                try {
                    authorize(profile, actor, "interact");
                    interact = true;
                } catch (SecurityException ignored) {
                    // Archived sessions and read-only callers cannot change execution placement.
                }
            }
            var advertised = view.path("commands");
            var commands = view.putArray("commands");
            for (var item : advertised) {
                String command = item.asText();
                if (OWNER_COMMANDS.contains(command) && !signedInOwner) continue;
                if ("configurePlacement".equals(command)
                        && (!interact || !profile.resolved().path("personalExecution").asBoolean()))
                    continue;
                if (("importContext".equals(command) || "evaluation".equals(command)) && !interact)
                    continue;
                commands.add(item);
            }
            return view;
        }
        boolean mutation = !"read".equals(scope);
        String part = TurnAdmissions.commandPart(requestId);
        String commandScope = ManagedProfileStore.primaryThread(key).storageKey();
        String digest = DurableJson.hash(List.of(operation, payload, actor));
        if (mutation) {
            var previous =
                    records.transaction(
                            commandScope,
                            tx -> {
                                if (profile.collaborative())
                                    SessionSharing.role(
                                            tx,
                                            profile,
                                            actor,
                                            scope.equals("lifecycle") ? "interact" : scope);
                                var value = tx.get(part);
                                if (value != null && !digest.equals(value.path("digest").asText()))
                                    throw new DurableException(
                                            DurableException.Code.CONFLICT,
                                            "Command identity reused");
                                if (value == null)
                                    tx.put(part, DurableJson.value(Map.of("digest", digest)));
                                return value;
                            });
            if (previous != null && previous.has("result")) return previous.get("result");
        }
        Object result = perform(key, actor, operation, payload, requestId);
        if (result instanceof CommandReceipt receipt) {
            var view = (ObjectNode) DurableJson.value(receipt);
            view.set("runId", view.remove("turnId"));
            result = view;
        }
        Object response = result;
        if (mutation)
            records.transaction(
                    commandScope,
                    tx -> {
                        tx.put(
                                part,
                                DurableJson.value(
                                        Map.of(
                                                "digest",
                                                digest,
                                                "operation",
                                                operation,
                                                "actor",
                                                actor,
                                                "payload",
                                                payload,
                                                "result",
                                                response)));
                        return null;
                    });
        return response;
    }

    private static final List<String> OWNER_COMMANDS =
            List.of(
                    "evaluation",
                    "configurePlacement",
                    "placement",
                    "importContext",
                    "exportContext");

    private Object perform(
            SessionKey key, JsonNode actor, String operation, JsonNode payload, String requestId) {
        return switch (operation) {
            case "retryTask" -> team.retry(key, actor, payload, admissions, this::freshPolicy);
            case "reconcileTask", "reauthorizeTask" -> team.recover(key, actor, operation, payload);
            case "teamAudit" -> team.audit(profiles.get(key), actor);
            case "taskTree" -> tasks.tree(key, payload.path("runId").asText());
            case "respondTask", "cancelTask", "steerTask" ->
                    team.control(key, actor, operation, payload, requestId);
            case "triggers", "createTrigger", "disableTrigger", "fireTrigger" ->
                    triggers.request(profiles.get(key), actor, operation, payload, requestId);
            case "file.put",
                    "file.get",
                    "file.content",
                    "files",
                    "artifacts",
                    "artifact.get",
                    "artifact.publish",
                    "artifact.delete",
                    "budget",
                    "budget.set" ->
                    resources.request(key, operation, payload, requestId);
            case "session" -> view(key);
            case "receipt" -> commandReceipt(key, payload.required("requestId").asText());
            case "metadata" -> {
                if (!payload.isObject())
                    throw new IllegalArgumentException("Metadata object required");
                payload.fieldNames()
                        .forEachRemaining(
                                name -> {
                                    if (!List.of("title", "metadata").contains(name))
                                        throw new IllegalArgumentException(
                                                "Only title and metadata can be updated");
                                });
                records.transaction(
                        key.storageKey(),
                        tx -> {
                            tx.put("platform:metadata", payload);
                            SessionIndex.changed(tx, key);
                            ManagedInbox.rename(tx.scope(ManagedTasks.scope(key)), key, payload);
                            return null;
                        });
                yield view(key);
            }
            case "fork" -> fork(key, actor, payload, requestId);
            case "lifecycle" -> {
                lifecycle(key, payload.required("state").asText(), requestId);
                yield view(key);
            }
            default -> runtime.request(key, operation, payload, requestId);
        };
    }

    // The platform Run ID identifies the submitted Turn. Kernel Runs are individual attempts.
    static ObjectNode publicTurn(TurnView turn) {
        var view = (ObjectNode) DurableJson.value(turn);
        view.set("runId", view.remove("turnId"));
        return view;
    }

    List<TurnView> turns(SessionKey key) {
        return runtime.turns(key);
    }

    private Object commandReceipt(SessionKey key, String requestId) {
        var command =
                records.snapshot(
                        ManagedProfileStore.primaryThread(key).storageKey(),
                        tx -> tx.get(TurnAdmissions.commandPart(requestId)));
        if (command == null || !command.has("result"))
            return runtime.request(
                    key, "receipt", DurableJson.value(Map.of("requestId", requestId)), "read");
        var result = new LinkedHashMap<String, Object>();
        result.put("requestId", requestId);
        result.put("status", command.has("result") ? "applied" : "pending");
        if (command.has("result")) result.put("result", command.get("result"));
        return result;
    }

    private Object fork(SessionKey source, JsonNode actor, JsonNode payload, String requestId) {
        var original = profiles.get(source);
        String id = payload.path("targetSessionId").asText("");
        if (!id.isBlank()) {
            var target = profiles.key(id);
            if (source.equals(target))
                throw new IllegalArgumentException("Fork target must differ");
            authorize(target, actor, "interact");
            var targetProfile = profiles.get(target);
            if (targetProfile.collaborative())
                throw new SecurityException("Cannot fork into a shared Session");
            if (!original.owner().equals(targetProfile.owner()))
                throw new SecurityException("Fork owner differs");
            runtime.fork(source, target, payload.required("position").asLong(), requestId, false);
            return view(target);
        }
        id = "fork-" + DurableJson.hash(List.of(source, requestId));
        var key = ManagedProfile.key(original.tenant(), original.namespace(), id);
        var definition =
                ManagedProfile.specification(
                        key,
                        original.binding().definitionVersion(),
                        original.binding().stateVersion());
        long position = payload.required("position").asLong();
        runtime.fork(source, key, position, requestId, true);
        profiles.admit(
                new ManagedProfile(
                        definition,
                        original.tenant(),
                        original.namespace(),
                        original.owner(),
                        original.resolved(),
                        original.model(),
                        original.tools()),
                profiles.policy(source));
        var forkedProfile = profiles.get(key);
        records.transaction(
                key.storageKey(),
                tx -> {
                    tx.put("platform:policy-root", DurableJson.value(source));
                    if (tx.get("platform:createdAt") == null) {
                        long created = tx.now();
                        tx.put("platform:createdAt", DurableJson.value(created));
                        var inherited = tx.scope(source.storageKey()).get("platform:view");
                        var resource =
                                (ObjectNode)
                                        DurableJson.value(inherited == null ? Map.of() : inherited);
                        resource.put("id", key.sessionId());
                        resource.put("createdAt", Instant.ofEpochMilli(created).toString());
                        resource.put("updatedAt", resource.path("createdAt").asText());
                        resource.put("status", "active");
                        resource.put("forkedFrom", source.sessionId());
                        resource.put("forkPosition", position);
                        tx.put("platform:view", resource);
                        var principal = tx.scope(source.storageKey()).get("platform:principal");
                        String creator =
                                principal == null
                                        ? "platform-user:" + forkedProfile.owner()
                                        : principal.asText();
                        tx.put("platform:principal", DurableJson.value(creator));
                        SessionIndex.register(tx, forkedProfile, creator);
                    }
                    ManagedInbox.register(tx, forkedProfile);
                    ManagedInbox.rebuild(tx.scope(ManagedTasks.scope(key)), key);
                    return null;
                });
        return view(key);
    }

    private void lifecycle(SessionKey key, String state, String requestId) {
        if (!List.of("active", "archived", "deleted").contains(state))
            throw new IllegalArgumentException("Invalid lifecycle");
        records.transaction(
                ManagedProfileStore.primaryThread(key).storageKey(),
                tx -> {
                    if (tx.get("platform:lifecycle") != null
                            && "deleted".equals(tx.get("platform:lifecycle").asText())
                            && !"deleted".equals(state))
                        throw new DurableException(
                                DurableException.Code.CONFLICT,
                                "Deleted Sessions cannot be reactivated");
                    tx.put("platform:lifecycle", DurableJson.value(state));
                    SessionIndex.changed(tx.scope(key.storageKey()), key);
                    ManagedInbox.touch(tx, key);
                    if (!"active".equals(state)) triggers.deactivate(tx);
                    if ("deleted".equals(state))
                        tx.schedule(
                                "platform-session-deletions",
                                key.sessionId(),
                                tx.now(),
                                DurableJson.value(key));
                    return null;
                });
        if (!"active".equals(state)) {
            runtime.cancelActive(key, requestId);
            tasks.stopBackground(key, requestId);
        }
    }

    public void maintain() {
        try {
            team.tick(runtime, admissions, this::freshPolicy);
            triggers.tick();
            inbox.project();
            inbox.backfill();
        } catch (RuntimeException failure) {
            System.getLogger(getClass().getName())
                    .log(System.Logger.Level.WARNING, "Pending task maintenance", failure);
        }
        for (var work : records.ready("platform-session-deletions", 64)) {
            var key = DurableJson.convert(work.value(), SessionKey.class);
            try {
                if (!admissions.settled(key)) {
                    runtime.cancelActive(key, "delete:" + key.sessionId());
                    records.transaction(
                            work.scope(),
                            tx -> {
                                tx.schedule(
                                        "platform-session-deletions",
                                        work.workId(),
                                        tx.now() + 1000,
                                        work.value());
                                return null;
                            });
                    continue;
                }
                String after =
                        records.transaction(
                                work.scope(),
                                tx ->
                                        tx.get("platform:delete-child-cursor") == null
                                                ? ""
                                                : tx.get("platform:delete-child-cursor").asText());
                var children =
                        records.transaction(
                                work.scope(), tx -> tx.keys("platform:child:", after, 100));
                for (var child : children) {
                    var childKey =
                            records.transaction(
                                    work.scope(),
                                    tx -> DurableJson.convert(tx.get(child), SessionKey.class));
                    lifecycle(childKey, "deleted", "parent-delete:" + key.sessionId());
                }
                records.transaction(
                        work.scope(),
                        tx -> {
                            boolean more = children.size() == 100;
                            if (more)
                                tx.put(
                                        "platform:delete-child-cursor",
                                        DurableJson.value(children.get(children.size() - 1)));
                            tx.schedule(
                                    "platform-session-deletions",
                                    work.workId(),
                                    more ? tx.now() : -1,
                                    work.value());
                            if (!more)
                                tx.schedule(
                                        "platform-sandbox-deletions",
                                        work.workId(),
                                        tx.now(),
                                        work.value());
                            return null;
                        });
            } catch (RuntimeException failure) {
                records.transaction(
                        work.scope(),
                        tx -> {
                            tx.schedule(
                                    "platform-session-deletions",
                                    work.workId(),
                                    tx.now() + 5000,
                                    work.value());
                            return null;
                        });
                System.getLogger(ManagedSessions.class.getName())
                        .log(System.Logger.Level.WARNING, "Session deletion pending", failure);
            }
        }
    }
}
