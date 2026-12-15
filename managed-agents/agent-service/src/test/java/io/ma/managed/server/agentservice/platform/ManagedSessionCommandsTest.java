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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeExecution;
import io.ma.managed.server.agentservice.execution.agentscope.ManagedAdmissions;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.web.auth.JwtService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;

class ManagedSessionCommandsTest extends ManagedUserApiTestBase {
    @TempDir Path directory;

    @Test
    void publishedResourceWithoutASessionSurvivesRetriesAndRevocation() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("revision.db"))) {
            var objects = new RecordObjectStore(records);
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var runtime =
                    userRuntime(
                            new TransactionalSessionBackend(
                                    records, objects, ManagedAdmissions.policy()),
                            profiles);
            var jwt = new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes");
            var control = mock(ManagedControlPlane.class);
            var definitions = mock(ManagedDefinitions.class);
            var sessions =
                    new ManagedSessions(
                            new AgentScopeExecution(runtime),
                            records,
                            profiles,
                            new ManagedAdmissions(records, runtime, profiles),
                            definitions,
                            control,
                            jwt,
                            objects);
            String agent = "00000000-0000-0000-0000-000000000001";
            var initial = ManagedDurablePlatformTest.profile("template");
            var resolved = (ObjectNode) initial.resolved().deepCopy();
            ((ObjectNode) resolved.required("session"))
                    .put("agentId", agent)
                    .put("agentVersion", 1);
            var template =
                    new ManagedProfile(
                            initial.session(),
                            initial.tenant(),
                            initial.namespace(),
                            initial.owner(),
                            resolved,
                            initial.model(),
                            initial.tools());
            var policy =
                    ((ObjectNode) ManagedDurablePlatformTest.policy())
                            .put("issued_at", 1)
                            .put("revision_policy", true);
            var view = Map.of("agentId", agent, "agentVersion", 1);
            var projection =
                    DurableJson.value(
                            Map.of(
                                    "principal",
                                    "platform-user:owner",
                                    "view",
                                    view,
                                    "resolved",
                                    resolved,
                                    "policy",
                                    policy));
            when(control.published(any(), eq(false), eq(false))).thenReturn(projection);
            when(definitions.freeze(any(), any(), any(), any())).thenReturn(template);
            var change =
                    DurableJson.value(
                            List.of(
                                    Map.of(
                                            "payload",
                                            Map.of(
                                                    "kind",
                                                    "release",
                                                    "owner",
                                                    "owner",
                                                    "agent",
                                                    agent,
                                                    "version",
                                                    1,
                                                    "revision",
                                                    1))));
            sessions.revisions.notifyRelease(change);
            sessions.revisions.reconcile();
            sessions.revisions.notifyRelease(change);
            assertEquals(0, records.ready(ManagedRevisions.QUEUE, 10).size());
            assertEquals(0, profiles.sessions("", 10).size());

            var headers = new HttpHeaders();
            headers.setBearerAuth(jwt.generate("owner", "owner", List.of("user")));
            var body = DurableJson.value(Map.of("agent", agent, "title", "A"));
            var first = DurableJson.value(sessions.create(body, headers, "r1"));
            var id = first.required("id").asText();
            assertEquals(
                    id,
                    profiles.get(profiles.key(id)).resolved().path("session").path("id").asText());
            var created = records.ready(SessionIndex.QUEUE, 2).get(0);
            assertEquals(1, created.value().path("revision").asLong());
            sessions.request(
                    profiles.key(id),
                    ManagedDurablePlatformTest.ACTOR,
                    "metadata",
                    DurableJson.value(Map.of("title", "Revised")),
                    "rename");
            SessionIndex.acknowledge(records, created);
            var renamed = records.ready(SessionIndex.QUEUE, 2).get(0);
            assertEquals("Revised", renamed.value().path("title").asText());
            assertEquals(2, renamed.value().path("revision").asLong());
            SessionIndex.acknowledge(records, renamed);
            assertEquals(0, records.ready(SessionIndex.QUEUE, 2).size());
            assertEquals(
                    id,
                    DurableJson.value(sessions.create(body, headers, "r1")).path("id").asText());
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(
                                    DurableException.class,
                                    () -> sessions.create(DurableJson.value(view), headers, "r1"))
                            .code());
            new PlatformDirectory(records)
                    .apply(
                            DurableJson.value(
                                    List.of(
                                            Map.of(
                                                    "payload",
                                                    policy.deepCopy()
                                                            .put("kind", "policy")
                                                            .put("issued_at", 2)
                                                            .put("enabled", false)))));
            assertThrows(SecurityException.class, () -> sessions.create(body, headers, "r2"));
            assertEquals(1, profiles.sessions("", 10).size());
            verify(control, never()).resolveRevision(any(), any());
        }
    }

    @Test
    void privateBindingHasAnImmutableTenantAndTarget() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("binding.db"))) {
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var sessions =
                    new ManagedSessions(
                            null,
                            records,
                            profiles,
                            null,
                            null,
                            null,
                            null,
                            new RecordObjectStore(records));
            String id = "00000000-0000-0000-0000-000000000003";
            var request =
                    (ObjectNode)
                            DurableJson.value(
                                    Map.of(
                                            "context",
                                            Map.of("tenant", "t", "sessionId", id),
                                            "binding",
                                            Map.of(
                                                    "id",
                                                    id,
                                                    "tenant",
                                                    "t",
                                                    "namespace",
                                                    "n",
                                                    "runtimeOwner",
                                                    "dataplane",
                                                    "contract",
                                                    Map.of("version", 3))));
            sessions.binding(request);
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(DurableException.class, () -> sessions.binding(request)).code());
            request.remove("binding");
            assertEquals(3, sessions.binding(request).path("contract").path("version").asInt());
            ((ObjectNode) request.required("context")).put("tenant", "other");
            assertThrows(SecurityException.class, () -> sessions.binding(request));
        }
    }

    @Test
    void archiveCanBeReactivatedButDeletionIsTerminal() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("lifecycle.db"))) {
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var userRuntime = userRuntime(backend, profiles);
            var profile = ManagedDurablePlatformTest.profile("lifecycle");
            profiles.admit(profile, ManagedDurablePlatformTest.policy());
            userRuntime.createSession(profile.session().key(), profile.binding().harness());
            var sessions =
                    new ManagedSessions(
                            new AgentScopeExecution(userRuntime),
                            records,
                            profiles,
                            new ManagedAdmissions(records, userRuntime, profiles),
                            mock(ManagedDefinitions.class),
                            mock(ManagedControlPlane.class),
                            new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes"),
                            new RecordObjectStore(records));
            var key = profile.session().key();
            sessions.request(
                    key,
                    ManagedDurablePlatformTest.ACTOR,
                    "lifecycle",
                    DurableJson.value(Map.of("state", "archived")),
                    "archive");
            assertThrows(
                    SecurityException.class,
                    () ->
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "submit",
                                    DurableJson.value(Map.of("input", "blocked")),
                                    "submit"));
            var active =
                    DurableJson.value(
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "lifecycle",
                                    DurableJson.value(Map.of("state", "active")),
                                    "activate"));
            assertEquals("active", active.path("lifecycle").asText());
            var deletion = DurableJson.value(Map.of("state", "deleted"));
            sessions.request(
                    key, ManagedDurablePlatformTest.ACTOR, "lifecycle", deletion, "delete");
            sessions.request(
                    key, ManagedDurablePlatformTest.ACTOR, "lifecycle", deletion, "delete");
            assertThrows(
                    DurableException.class,
                    () ->
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "lifecycle",
                                    DurableJson.value(Map.of("state", "active")),
                                    "resurrect"));
        }
    }

    @Test
    void lostApprovalResponseCanBeRetriedAfterTheRunHasConsumedIt() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("commands.db"))) {
            var backend =
                    spy(
                            new TransactionalSessionBackend(
                                    records,
                                    new RecordObjectStore(records),
                                    ManagedAdmissions.policy()));
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var userRuntime = userRuntime(backend, profiles);
            var profile = ManagedDurablePlatformTest.profile("commands");
            var key = profile.session().key();
            profiles.admit(profile, ManagedDurablePlatformTest.policy());
            userRuntime.createSession(profile.session().key(), profile.binding().harness());
            var admissions = new ManagedAdmissions(records, userRuntime, profiles);
            var receipt =
                    admissions.submit(
                            key,
                            "submit",
                            DurableJson.value("question"),
                            ManagedDurablePlatformTest.ACTOR,
                            4);
            var lease =
                    backend.claim(new ThreadKey(key, "main"), "brain", Duration.ofSeconds(30))
                            .orElseThrow();
            var frame = backend.frame(lease);
            backend.commit(
                    lease,
                    new Commit(
                            "wait",
                            frame.turn().revision(),
                            frame.checkpoint(),
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(
                                    new EventInput(
                                            "confirmation",
                                            "interaction.requested",
                                            DurableJson.value(
                                                    Map.of(
                                                            "id",
                                                            DurableJson.hash(
                                                                    List.of(
                                                                            receipt.runId(),
                                                                            "call")),
                                                            "requestId",
                                                            "call",
                                                            "threadId",
                                                            "main",
                                                            "turnId",
                                                            receipt.runId(),
                                                            "key",
                                                            "interaction:call",
                                                            "kind",
                                                            "confirmation",
                                                            "status",
                                                            "pending",
                                                            "automatic",
                                                            false)))),
                            TurnStatus.WAITING,
                            new WaitCondition("interaction:call", 0),
                            null,
                            null,
                            null));
            var sessions =
                    new ManagedSessions(
                            new AgentScopeExecution(userRuntime),
                            records,
                            profiles,
                            admissions,
                            mock(ManagedDefinitions.class),
                            mock(ManagedControlPlane.class),
                            new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes"),
                            new RecordObjectStore(records));
            var lost = new AtomicBoolean(true);
            doAnswer(
                            call -> {
                                var result = call.callRealMethod();
                                if (lost.getAndSet(false))
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE, "lost reply");
                                return result;
                            })
                    .when(backend)
                    .control(any(), any());
            var answer =
                    DurableJson.value(
                            Map.of(
                                    "runId",
                                    receipt.runId(),
                                    "interactionId",
                                    DurableJson.hash(List.of(receipt.runId(), "call")),
                                    "response",
                                    true));
            assertThrows(
                    DurableException.class,
                    () ->
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "respond",
                                    answer,
                                    "approval"));
            var next =
                    backend.claim(new ThreadKey(key, "main"), "recovered", Duration.ofSeconds(30))
                            .orElseThrow();
            var current = backend.frame(next);
            backend.commit(
                    next,
                    new Commit(
                            "finish",
                            current.turn().revision(),
                            current.checkpoint(),
                            List.of(),
                            List.of(),
                            List.of("approval"),
                            List.of(),
                            TurnStatus.SUCCEEDED,
                            null,
                            DurableJson.value("done"),
                            null,
                            null));
            sessions.request(key, ManagedDurablePlatformTest.ACTOR, "respond", answer, "approval");
            var status =
                    DurableJson.value(
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "receipt",
                                    DurableJson.value(Map.of("requestId", "approval")),
                                    "read"));
            assertEquals("applied", status.path("status").asText());
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(
                                    DurableException.class,
                                    () ->
                                            sessions.request(
                                                    key,
                                                    ManagedDurablePlatformTest.ACTOR,
                                                    "cancel",
                                                    DurableJson.value(
                                                            Map.of("runId", receipt.runId())),
                                                    "approval"))
                            .code());
        }
    }
}
