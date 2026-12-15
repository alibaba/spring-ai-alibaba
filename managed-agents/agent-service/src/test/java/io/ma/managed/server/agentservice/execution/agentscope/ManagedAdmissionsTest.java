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
package io.ma.managed.server.agentservice.execution.agentscope;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSession;
import io.agentscope.durable.DurableTypes.Snapshot;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.SessionBackend;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedAdmissionsTest {
    @TempDir Path directory;

    @Test
    void deletionBarrierTraversesEveryPageAndRequiresSealedDescendants() {
        var backend = mock(SessionBackend.class);
        var idle = mock(Snapshot.class);
        when(idle.turns()).thenReturn(List.of());
        var runtime = mock(DurableRuntime.class);
        when(runtime.backend()).thenReturn(backend);
        var idleSession = mock(DurableSession.class);
        when(idleSession.snapshot()).thenReturn(idle);
        when(runtime.getSession(any())).thenReturn(idleSession);
        var root = ManagedProfile.key("tenant", "namespace", "root");
        var busy = ManagedProfile.key("tenant", "namespace", "grandchild");
        var run = mock(TurnView.class);
        when(run.status()).thenReturn(TurnStatus.RUNNING);
        var snapshot = mock(Snapshot.class);
        when(snapshot.turns()).thenReturn(List.of(run));
        var busySession = mock(DurableSession.class);
        when(busySession.snapshot()).thenReturn(snapshot);
        when(runtime.getSession(busy)).thenReturn(busySession);
        try (var records = JdbcRecordStore.sqlite(directory.resolve("barrier.db"))) {
            var admissions =
                    new ManagedAdmissions(records, runtime, mock(ManagedProfileStore.class));
            records.transaction(
                    ManagedProfileStore.primaryThread(root).storageKey(),
                    tx -> {
                        tx.put("platform:lifecycle", DurableJson.value("deleted"));
                        return null;
                    });
            for (int i = 0; i <= 100; i++) {
                var child = ManagedProfile.key("tenant", "namespace", "child-" + i);
                String key = "platform:child:" + String.format("%03d", i);
                records.transaction(
                        ManagedProfileStore.primaryThread(root).storageKey(),
                        tx -> {
                            tx.put(key, DurableJson.value(child));
                            return null;
                        });
                records.transaction(
                        ManagedProfileStore.primaryThread(child).storageKey(),
                        tx -> {
                            tx.put("platform:lifecycle", DurableJson.value("deleted"));
                            return null;
                        });
            }
            var last = ManagedProfile.key("tenant", "namespace", "child-100");
            records.transaction(
                    ManagedProfileStore.primaryThread(last).storageKey(),
                    tx -> {
                        tx.put("platform:child:nested", DurableJson.value(busy));
                        return null;
                    });
            records.transaction(
                    ManagedProfileStore.primaryThread(busy).storageKey(),
                    tx -> {
                        tx.put("platform:lifecycle", DurableJson.value("deleted"));
                        return null;
                    });
            assertFalse(
                    admissions.sandboxSettled(root),
                    "A grandchild on the second page is still executing");
            when(run.status()).thenReturn(TurnStatus.SUCCEEDED);
            assertTrue(admissions.sandboxSettled(root));
            records.transaction(
                    ManagedProfileStore.primaryThread(busy).storageKey(),
                    tx -> {
                        tx.put("platform:lifecycle", DurableJson.value("active"));
                        return null;
                    });
            assertFalse(
                    admissions.sandboxSettled(root),
                    "Idle but open admission is not a deletion barrier");
        }
    }
}
