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
package io.ma.managed.server.toolworker.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.Executor;
import io.agentscope.durable.worker.TransactionalExecutionStore;
import io.agentscope.durable.worker.WorkerRuntime;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeHandsTest {
    @TempDir Path directory;

    private static ObjectNode job() {
        return (ObjectNode)
                DurableJson.parse(
                        """
                        {"sessionId":"s1","threadId":"main","turnId":"t1","callId":"c1",
                         "name":"probe__ping","args":{},"executionId":"e1","iteration":1,"action":"start",
                         "binding":{"metadata":{"sessionNamespace":"tenant","binding":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}}
                        """);
    }

    private WorkerRuntime start(JdbcRecordStore records, Executor target) {
        var worker =
                WorkerRuntime.builder()
                        .executionStore(
                                new TransactionalExecutionStore(records, "platform-runtime-hands"))
                        .resolver(request -> target)
                        .build();
        worker.start();
        return worker;
    }

    @Test
    void lostReceiptAfterCompletionCanBeQueriedByReplacementWithoutAnotherEffect()
            throws Exception {
        var provider = mock(Executor.class);
        when(provider.capabilities()).thenReturn(new Executor.Capabilities(false, false, false));
        when(provider.startExecution(any()))
                .thenReturn(
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                "original",
                                DurableJson.value("response"),
                                null));
        var job = job();
        var path = directory.resolve("ledger.db");
        try (var records = JdbcRecordStore.sqlite(path);
                var worker = start(records, provider)) {
            var result = RuntimeHands.observe(worker.localExecutor(), job, () -> "allowed");
            for (int i = 0; i < 200 && result.path("status").asText().equals("running"); i++) {
                Thread.sleep(25);
                result = RuntimeHands.observe(worker.localExecutor(), job, () -> "allowed");
            }
            assertEquals("succeeded", result.path("status").asText(), result.toString());
        }
        // Drop the observation before sending anything back to the Runtime.
        try (var records = JdbcRecordStore.sqlite(path);
                var worker = start(records, provider)) {
            var store = new TransactionalExecutionStore(records, "platform-runtime-hands");
            var publication =
                    store.claimPublications(1, 1, Duration.ofSeconds(30)).get(0).publication();
            var completion = RuntimeHands.completion(publication.events().get(0));
            assertEquals("succeeded", completion.path("status").asText());
            assertEquals("e1", completion.path("handle").asText());
            assertEquals("response", completion.path("result").asText());
            assertEquals(completion, RuntimeHands.completion(publication.events().get(0)));
            store.finishPublication(publication, true);
            assertEquals(0, store.pendingPublications(1).size());
            var result =
                    RuntimeHands.observe(
                            worker.localExecutor(),
                            job.put("iteration", 2).put("action", "recover"),
                            () -> {
                                throw new AssertionError("A saved result needs no start grant");
                            });
            assertEquals("succeeded", result.path("status").asText());
            assertEquals("response", result.path("result").asText());
            assertEquals(2, result.path("iteration").asInt());
        }
        verify(provider).startExecution(any());
    }

    @Test
    void neverDispatchAgainIfAPreviouslyReportedHandleCannotBeLocated() throws Exception {
        var engine = mock(Executor.class);
        when(engine.query(any(), any())).thenReturn(ExecutionResult.missing());
        var job = job().put("action", "recover").put("handle", "e1");
        assertEquals(
                "unknown",
                RuntimeHands.observe(engine, job, () -> "allowed").path("status").asText());
        verify(engine, never()).startExecution(any());
    }

    @Test
    void cannotRestartAfterGrantLossEvenWhenTheLedgerIsEmpty() throws Exception {
        var engine = mock(Executor.class);
        when(engine.query(any(), any())).thenReturn(ExecutionResult.missing());
        var job = job().put("action", "recover");
        assertEquals(
                "unknown",
                RuntimeHands.observe(engine, job, () -> "denied").path("status").asText());
        assertThrows(IOException.class, () -> RuntimeHands.observe(engine, job, () -> "deferred"));
        verify(engine, never()).startExecution(any());
    }
}
