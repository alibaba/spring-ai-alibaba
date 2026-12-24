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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeExecution;
import io.ma.managed.server.agentservice.execution.agentscope.ManagedAdmissions;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedChildrenTest extends ManagedUserApiTestBase {
    @TempDir Path directory;

    private static ManagedProfile parent(String id) {
        var template = ManagedDurablePlatformTest.profile("template-" + id);
        var resolved =
                DurableJson.value(
                        Map.of(
                                "session",
                                Map.of("id", id, "ownerId", "owner"),
                                "agentSnapshot",
                                Map.of("name", "parent"),
                                "childAgents",
                                Map.of("worker", template.resolved())));
        var tool =
                new ManagedProfile.Tool(
                        ManagedProfile.Kind.CHILD,
                        DurableJson.value(
                                Map.of(
                                        "name",
                                        "agent__worker",
                                        "parameters",
                                        Map.of("type", "object"))),
                        DurableJson.value(template),
                        ManagedProfile.Permission.ALLOW);
        var tools = Map.of("agent__worker", tool);
        return new ManagedProfile(
                ManagedProfile.specification(
                        ManagedProfile.key("tenant", "default", id),
                        ManagedProfile.version(resolved, template.model(), tools),
                        template.binding().stateVersion()),
                "tenant",
                "default",
                "owner",
                resolved,
                template.model(),
                tools);
    }

    @Test
    void admissionAndCancellationAreDurableAndScopedToTheParent() {
        var first = parent("parent-one");
        var second = parent("parent-two");
        assertEquals(first.binding().definitionVersion(), second.binding().definitionVersion());
        try (var records = JdbcRecordStore.sqlite(directory.resolve("children.db"))) {
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var userRuntime = userRuntime(backend, profiles);
            var admissions = new ManagedAdmissions(records, userRuntime, profiles);
            var children =
                    new ManagedChildren(
                            new AgentScopeExecution(userRuntime), records, profiles, admissions);
            ExecutionRequest original = null;
            for (var parent : new ManagedProfile[] {first, second}) {
                profiles.admit(parent, ManagedDurablePlatformTest.policy());
                userRuntime.createSession(parent.session().key(), parent.binding().harness());
                var run =
                        admissions.submit(
                                parent.session().key(),
                                "parent-submit",
                                DurableJson.value("input"),
                                ManagedDurablePlatformTest.ACTOR,
                                5);
                var request =
                        new ExecutionRequest(
                                "same-execution",
                                new ThreadKey(parent.session().key(), "main"),
                                run.runId(),
                                parent.binding("agent__worker", "platform")
                                        .call("child", DurableJson.value(Map.of("input", "work"))));
                assertEquals(
                        Optional.empty(),
                        children.cancellationTarget(
                                request.session(), request.turnId(), request.executionId()));
                var pending = children.cancel(request, null);
                assertEquals(
                        ManagedChildren.childSession(request),
                        children.cancellationTarget(
                                        request.session(), request.turnId(), request.executionId())
                                .orElseThrow());
                assertEquals(
                        Optional.empty(),
                        children.cancellationTarget(
                                request.session(), "different-run", request.executionId()));
                assertEquals(ExecutionState.CANCELLED, pending.state());
                try (var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .resolver(
                                        ManagedProfile.HARNESS,
                                        ignored ->
                                                AgentScopeAdapter.forHarness(
                                                        binding -> {
                                                            throw new AssertionError(
                                                                    "A cancelled child must not"
                                                                            + " invoke the agent");
                                                        },
                                                        Map.of()))
                                .build()) {
                    runtime.tick(new ThreadKey(ManagedChildren.childSession(request), "main"));
                }
                var cancelled = children.query(request, pending.handle());
                assertEquals(ExecutionState.CANCELLED, cancelled.state());
                assertEquals(cancelled, children.startExecution(request));
                assertEquals(
                        1, backend.snapshot(ManagedChildren.childSession(request)).turns().size());
                assertEquals(
                        ManagedDurablePlatformTest.ACTOR,
                        records.transaction(
                                ManagedProfileStore.primaryThread(
                                                ManagedChildren.childSession(request))
                                        .storageKey(),
                                tx ->
                                        tx.get(ManagedAdmissions.RUN + cancelled.handle())
                                                .required("actor")));
                assertFalse(
                        records.transaction(
                                        ManagedProfileStore.primaryThread(parent.session().key())
                                                .storageKey(),
                                        tx -> tx.keys("platform:child:", "", 10))
                                .isEmpty());
                if (original != null)
                    assertNotEquals(
                            ManagedChildren.childSession(original),
                            ManagedChildren.childSession(request));
                original = request;
            }
            var restarted =
                    new ManagedChildren(
                            new AgentScopeExecution(userRuntime), records, profiles, admissions);
            assertEquals(ExecutionState.CANCELLED, restarted.startExecution(original).state());
        }
    }
}
