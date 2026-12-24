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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.agentservice.execution.TurnAdmissions.SubmitReceipt;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeExecution;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeHarness;
import io.ma.managed.server.agentservice.execution.agentscope.ManagedAdmissions;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.web.auth.JwtService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import reactor.test.StepVerifier;

class ManagedUserApiIntegrationTest {
    @TempDir Path directory;

    private ManagedSessions sessions(
            DurableRuntime runtime,
            RecordStore records,
            ManagedProfileStore profiles,
            JwtService jwt) {
        return new ManagedSessions(
                new AgentScopeExecution(runtime),
                records,
                profiles,
                new ManagedAdmissions(records, runtime, profiles),
                mock(ManagedDefinitions.class),
                mock(ManagedControlPlane.class),
                jwt,
                new RecordObjectStore(records));
    }

    @Test
    void deliveryLeaseAndInboxSurviveHostReplacement() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("delivery.db"))) {
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var profile = ManagedDurablePlatformTest.profile("delivery");
            profiles.admit(profile, ManagedDurablePlatformTest.policy());
            var key = profile.session().key();
            var jwt = new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes");
            var headers = new HttpHeaders();
            headers.setBearerAuth(jwt.generate("owner", "owner", List.of()));
            try (var first =
                            AgentScopeHarness.builder(backend, profiles, LiveEvents.local())
                                    .build();
                    var second =
                            AgentScopeHarness.builder(backend, profiles, LiveEvents.local())
                                    .build()) {
                var a = sessions(first, records, profiles, jwt);
                var b = sessions(second, records, profiles, jwt);
                records.transaction(
                        key.storageKey(),
                        tx -> {
                            tx.put("platform:createdAt", DurableJson.value(tx.now()));
                            tx.put(
                                    "platform:metadata",
                                    DurableJson.value(Map.of("title", "Archive Search")));
                            ManagedInbox.register(tx, profile);
                            return null;
                        });
                var actor = (ObjectNode) ManagedDurablePlatformTest.ACTOR.deepCopy();
                actor.set(
                        "source",
                        DurableJson.value(Map.of("channel", "feishu", "subject", "personal")));
                var receipt =
                        (SubmitReceipt)
                                a.request(
                                        key,
                                        actor,
                                        "submit",
                                        DurableJson.value(Map.of("input", "private prompt")),
                                        "original");
                var ref = DurableJson.value(Map.of("runId", receipt.runId()));
                assertEquals(
                        "WAITING",
                        DurableJson.value(b.request(key, actor, "claimDelivery", ref, "poll"))
                                .path("state")
                                .asText());
                a.request(key, ManagedDurablePlatformTest.ACTOR, "cancel", ref, "stop");
                var grant = DurableJson.value(b.request(key, actor, "claimDelivery", ref, "first"));
                assertNotNull(grant.get("lease"));
                assertEquals(false, grant.path("summary").asText().contains("private prompt"));
                assertEquals(
                        false,
                        DurableJson.value(a.request(key, actor, "claimDelivery", ref, "second"))
                                .has("lease"));
                var ack = (ObjectNode) ref.deepCopy();
                ack.put("receipt", "remote-id").put("lease", "wrong-lease");
                assertThrows(
                        DurableException.class,
                        () -> a.request(key, actor, "ackDelivery", ack, "wrong"));
                ack.set("lease", grant.required("lease"));
                for (var host : List.of(a, b)) {
                    var result =
                            DurableJson.value(host.request(key, actor, "ackDelivery", ack, "ack"));
                    assertEquals("DELIVERED", result.path("state").asText());
                    assertEquals(1, result.path("attempts").asInt());
                }
                var page =
                        DurableJson.value(
                                b.inbox(
                                        headers,
                                        DurableJson.value(
                                                Map.of("view", "recent", "q", "SEARCH"))));
                assertEquals(key.sessionId(), page.path("items").get(0).path("sessionId").asText());
                assertEquals(
                        0,
                        DurableJson.value(
                                        a.inbox(
                                                headers,
                                                DurableJson.value(
                                                        Map.of(
                                                                "view",
                                                                "recent",
                                                                "q",
                                                                "private prompt"))))
                                .path("items")
                                .size());
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                b.inbox(
                                        headers,
                                        DurableJson.value(
                                                Map.of("view", "recent", "after", "event:0:"))));
            }
        }
    }

    @Test
    void independentApiHostsShareCommandsHistoryAndResumableSseWithoutBrain() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("api.db"))) {
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var profile = ManagedDurablePlatformTest.profile("api-only");
            profiles.admit(profile, ManagedDurablePlatformTest.policy());
            try (var apiA =
                            AgentScopeHarness.builder(backend, profiles, LiveEvents.local())
                                    .build();
                    var apiB =
                            AgentScopeHarness.builder(backend, profiles, LiveEvents.local())
                                    .build()) {
                var jwt = new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes");
                var headers = new HttpHeaders();
                headers.setBearerAuth(jwt.generate("owner", "owner", List.of()));
                var a = sessions(apiA, records, profiles, jwt);
                var b = sessions(apiB, records, profiles, jwt);
                var controller = new ManagedSessionController(b);
                var key = profile.session().key();
                var actor = ManagedDurablePlatformTest.ACTOR;
                var receipt =
                        (SubmitReceipt)
                                a.request(
                                        key,
                                        actor,
                                        "submit",
                                        DurableJson.value(Map.of("input", "hello")),
                                        "request");
                var recorded =
                        DurableJson.value(
                                b.request(
                                        key,
                                        actor,
                                        "receipt",
                                        DurableJson.value(Map.of("requestId", "request")),
                                        "lookup"));
                assertEquals("applied", recorded.required("status").asText());
                assertEquals(
                        receipt.runId(), recorded.required("result").required("runId").asText());
                var replay =
                        controller.stream(key.sessionId(), null, null, headers)
                                .take(4)
                                .collectList()
                                .block(Duration.ofSeconds(5));
                assertNotNull(replay);
                StepVerifier.create(
                                controller.stream(key.sessionId(), null, null, headers).take(4), 1)
                        .expectNextMatches(event -> "session.created".equals(event.event()))
                        .thenAwait(Duration.ofMillis(100))
                        .thenRequest(3)
                        .expectNextMatches(event -> "thread.created".equals(event.event()))
                        .expectNextMatches(event -> "run.queued".equals(event.event()))
                        .expectNextMatches(event -> "message.completed".equals(event.event()))
                        .expectComplete()
                        .verify(Duration.ofSeconds(5));
                assertEquals(
                        List.of(
                                "session.created",
                                "thread.created",
                                "run.queued",
                                "message.completed"),
                        replay.stream().map(e -> e.event()).toList());
                assertEquals(
                        TurnStatus.QUEUED,
                        apiA.getSession(key).getTurn(receipt.runId()).status().status(),
                        "SSE close never cancels");
                assertEquals(1, apiB.getSession(key).history(null, 10).items().size());
                var cancel = DurableJson.value(Map.of("runId", receipt.runId()));
                var accepted = b.request(key, actor, "cancel", cancel, "cancel");
                assertEquals(
                        DurableJson.value(accepted),
                        DurableJson.value(a.request(key, actor, "cancel", cancel, "cancel")));
                var resumed =
                        controller.stream(key.sessionId(), replay.get(3).id(), null, headers)
                                .take(2)
                                .collectList()
                                .block(Duration.ofSeconds(5));
                assertNotNull(resumed);
                var reconnect = new HttpHeaders();
                reconnect.addAll(headers);
                reconnect.set("Last-Event-ID", replay.get(3).id());
                var fromHeader =
                        controller.stream(key.sessionId(), replay.get(0).id(), null, reconnect)
                                .take(2)
                                .collectList()
                                .block(Duration.ofSeconds(5));
                assertNotNull(fromHeader);
                assertEquals(
                        resumed.stream().map(e -> e.id()).toList(),
                        fromHeader.stream().map(e -> e.id()).toList());
                assertEquals(
                        List.of("run.cancel_requested", "run.cancelled"),
                        resumed.stream().map(e -> e.event()).toList());
                assertEquals(
                        TurnStatus.CANCELLED,
                        apiB.getSession(key).getTurn(receipt.runId()).result().status());
                assertThrows(IllegalStateException.class, apiA::start);
                var revoked = profiles.policy(key).deepCopy();
                ((ObjectNode) revoked).put("enabled", false);
                StepVerifier.create(
                                controller.stream(
                                        key.sessionId(), resumed.get(0).id(), null, headers))
                        .assertNext(
                                event -> {
                                    assertEquals("run.cancelled", event.event());
                                    profiles.policy(
                                            key, DurableJson.hash(profiles.policy(key)), revoked);
                                })
                        .expectComplete()
                        .verify(Duration.ofSeconds(20));
                assertThrows(
                        SecurityException.class,
                        () ->
                                controller.stream(key.sessionId(), null, null, headers)
                                        .blockFirst(Duration.ofSeconds(5)));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void forkPublishesOnlyAnAtomicallyCreatedDestination(boolean preCreatedTarget) {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("fork-publication.db"))) {
            var backend = new TransactionalSessionBackend(records);
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var profile = ManagedDurablePlatformTest.profile("fork-source");
            profiles.admit(profile, ManagedDurablePlatformTest.policy());
            var source = profile.session().key();
            var requestId = "fork";
            var target =
                    ManagedProfile.key(
                            profile.tenant(),
                            profile.namespace(),
                            "fork-" + DurableJson.hash(List.of(source, requestId)));
            var baseline = DurableJson.value(Map.of("state", "checkpoint"));
            var attempts = new ArrayList<Boolean>();
            if (preCreatedTarget)
                backend.create(
                        ManagedProfile.specification(
                                target,
                                profile.binding().definitionVersion(),
                                profile.binding().stateVersion()));
            try (var api =
                    DurableRuntime.builder()
                            .backend(backend)
                            .definitionResolver((key, name) -> profiles.get(key).binding())
                            .checkpoints(
                                    ManagedProfile.HARNESS,
                                    (store, restore) -> {
                                        var missing =
                                                assertThrows(
                                                        DurableException.class,
                                                        () ->
                                                                profiles.get(
                                                                        restore.target()
                                                                                .key()
                                                                                .session()));
                                        assertEquals(
                                                DurableException.Code.NOT_FOUND, missing.code());
                                        assertEquals(target, restore.target().key().session());
                                        if (!preCreatedTarget) {
                                            var absent =
                                                    assertThrows(
                                                            DurableException.class,
                                                            () -> store.session(target));
                                            assertEquals(
                                                    DurableException.Code.NOT_FOUND, absent.code());
                                        }
                                        attempts.add(restore.createSession());
                                        return store.restore(
                                                new Restoration(
                                                        restore.requestId(),
                                                        restore.expectedPosition(),
                                                        restore.target(),
                                                        baseline,
                                                        List.of(),
                                                        List.of(),
                                                        restore.createSession()));
                                    })
                            .build()) {
                api.createSession(source, profile.binding().harness());
                var service =
                        sessions(
                                api,
                                records,
                                profiles,
                                new JwtService(
                                        "fixture-signing-secret-of-at-least-thirty-two-bytes"));
                var input = DurableJson.value(Map.of("position", 0));
                if (preCreatedTarget) {
                    var conflict =
                            assertThrows(
                                    DurableException.class,
                                    () ->
                                            service.request(
                                                    source,
                                                    ManagedDurablePlatformTest.ACTOR,
                                                    "fork",
                                                    input,
                                                    requestId));
                    assertEquals(DurableException.Code.CONFLICT, conflict.code());
                    assertEquals(List.of(true), attempts);
                    assertEquals(
                            DurableException.Code.NOT_FOUND,
                            assertThrows(DurableException.class, () -> profiles.get(target))
                                    .code());
                    return;
                }
                var fork =
                        DurableJson.value(
                                service.request(
                                        source,
                                        ManagedDurablePlatformTest.ACTOR,
                                        "fork",
                                        input,
                                        requestId));
                assertEquals(target, profiles.key(fork.required("id").asText()));
                assertEquals(target, api.getSession(target).key());
                assertEquals(profile.owner(), profiles.get(target).owner());
                assertEquals(
                        baseline,
                        backend.checkpoint(api.getSession(target).mainThread().key(), 1)
                                .checkpoint());
                assertEquals(
                        DurableJson.hash(fork),
                        DurableJson.hash(
                                service.request(
                                        source,
                                        ManagedDurablePlatformTest.ACTOR,
                                        "fork",
                                        input,
                                        requestId)));
                assertEquals(List.of(true), attempts);
            }
        }
    }
}
