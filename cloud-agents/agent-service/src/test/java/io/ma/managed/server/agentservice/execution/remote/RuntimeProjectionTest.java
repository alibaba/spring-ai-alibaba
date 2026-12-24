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
package io.ma.managed.server.agentservice.execution.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class RuntimeProjectionTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void failedChildDiagnosticsAreProjectedAsAnError() throws Exception {
        var turn =
                json.readTree(
                        """
                        {"turnId":"child","status":"failed","output":"Harness step failed"}
                        """);
        var run = RuntimeProjection.run(turn);
        assertEquals("Harness step failed", run.required("error").asText());
        assertFalse(run.has("output"));
        assertFalse(run.has("waiting"));
    }

    @Test
    void deniedToolsRemainDistinctFromExecutionErrors() throws Exception {
        var snapshot =
                json.readTree(
                        """
                        {"sessionId":"s","sequence":"5","cursor":"x","turns":[],"messages":[],
                         "tools":[{"executionId":"a","turnId":"t","status":"failed","denied":true},
                                  {"executionId":"b","turnId":"t","status":"failed"}],
                         "threads":[],"interactions":[]}
                        """);
        var tools = RuntimeProjection.snapshot(snapshot).at("/projection/tools");
        assertEquals("denied", tools.at("/a/data/status").asText());
        assertEquals("tool.denied", tools.at("/a/type").asText());
        assertEquals("failed", tools.at("/b/data/status").asText());
        assertEquals("failed", snapshot.at("/tools/0/status").asText());

        var events =
                json.readTree(
                        """
                        {"cursor":"x","highWatermark":"5","hasMore":false,"events":[
                         {"type":"tool.failed","seq":"5","sessionId":"s","cursor":"x",
                          "data":{"status":"failed","denied":true}}]}
                        """);
        var event = RuntimeProjection.events(events).at("/events/0");
        assertEquals("tool.denied", event.path("type").asText());
        assertEquals("denied", event.at("/data/status").asText());
        assertEquals("failed", events.at("/events/0/data/status").asText());
    }

    @Test
    void supplementaryInputIsVisibleEvenWhileWaitingForApproval() throws Exception {
        var snapshot =
                json.readTree(
                        """
                        {"sessionId":"s","sequence":"5","cursor":"x","turns":[],"messages":[],
                         "tools":[],"threads":[],"interactions":[],"pendingInputs":[
                          {"turnId":"t","requestId":"abc","subject":"owner","input":"check status"}]}
                        """);
        var entry = RuntimeProjection.snapshot(snapshot).at("/projection/messages/pending:abc");
        assertEquals("t", entry.path("turnId").asText());
        assertEquals("steer", entry.path("inputKind").asText());
        assertEquals("check status", entry.path("text").asText());
        assertFalse(entry.required("complete").asBoolean());
    }
}
