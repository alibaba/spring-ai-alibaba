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
import static org.junit.jupiter.api.Assertions.assertSame;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ApprovalVisibilityTest {
    @Test
    void filterEveryReadWithoutModifyingTheOriginalReceiptOrTheApproversView() {
        var item =
                Map.of(
                        "id",
                        "id",
                        "call",
                        Map.of("name", "publish", "arguments", Map.of("body", "private")));
        var snapshot = Map.of("projection", Map.of("interactions", Map.of("id", item)));
        var session = Map.of("snapshot", snapshot);
        var cases =
                Map.of(
                        "snapshot", snapshot,
                        "session", session,
                        "receipt", Map.of("result", session),
                        "interactions", List.of(item),
                        "taskTree", Map.of("tasks", List.of(Map.of("pending", List.of(item)))));
        cases.forEach(
                (op, input) -> {
                    JsonNode full = DurableJson.value(input);
                    JsonNode viewer = (JsonNode) ApprovalVisibility.project(op, full, () -> false);
                    assertFalse(viewer.toString().contains("private"));
                    assertEquals("publish", viewer.findValue("name").textValue());
                    assertEquals(Boolean.FALSE, viewer.findValue("canRespond").booleanValue());
                    assertSame(full, ApprovalVisibility.project(op, full, () -> true));
                    assertEquals("private", full.findValue("body").textValue());
                });
    }
}
