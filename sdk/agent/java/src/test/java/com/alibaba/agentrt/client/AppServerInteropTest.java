/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.agentrt.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfSystemProperty(named = "agentrt.test.cli", matches = ".+")
class AppServerInteropTest {
    @Test
    void roundTripsTheReviewedSummaryWithoutDispatchingATurn(@TempDir Path home) throws Exception {
        var launcher =
                new ProcessBuilder(
                                "node",
                                System.getProperty("agentrt.test.cli"),
                                "server",
                                "--harness",
                                "spring-ai",
                                "--mode",
                                "remote")
                        .redirectError(ProcessBuilder.Redirect.INHERIT);
        var env = launcher.environment();
        env.keySet().retainAll(Set.of("PATH", "HOME", "TMPDIR", "SystemRoot", "TEMP"));
        env.put("AGENTRT_LOCAL_PORT", "0");
        env.put("AGENTRT_APP_HOME", home.toString());
        env.put("AGENTRT_HOME", home.toString());
        var app = launcher.start();
        try {
            var address =
                    Pattern.compile("http://127[.]0[.]0[.]1:[0-9]+")
                            .matcher(app.inputReader().readLine());
            assertTrue(address.find());
            var tokens = new Properties();
            try (var reader = Files.newBufferedReader(home.resolve("local.env"))) {
                tokens.load(reader);
            }
            var client =
                    AgentConnection.local(
                            address.group(), () -> tokens.getProperty("AGENTRT_TOKEN"));
            var src = client.createSession("default", "Original");
            assertEquals(0, src.placement().required("revision").asLong());
            var select = JsonNodeFactory.instance.objectNode().put("summary", "复核 🚀");
            select.putArray("turnIds");
            var preview = src.exportContext(select);
            String reviewed = preview.required("digest").asText();
            var dest = client.importSession(preview, reviewed, "default", "roundtrip");
            var retry = client.importSession(preview, reviewed, "default", "roundtrip");
            assertEquals(dest.sessionId(), retry.sessionId());
            var snapshot = dest.snapshot();
            assertTrue(snapshot.required("turns").isEmpty());
            assertEquals(src.sessionId(), snapshot.at("/origin/sessionId").asText());
            for (int i = 0; i < 3; i++) src.submit("read-" + i, "message " + i);
            var recent = src.snapshot(1);
            assertEquals(1, recent.required("windowSize").asInt());
            assertEquals(2, recent.required("messages").size());
            var page = src.historyBefore(recent.required("historyCursor").asText(), 1);
            assertEquals(1, page.required("items").size());
        } finally {
            app.destroy();
            if (!app.waitFor(6, TimeUnit.SECONDS)) app.destroyForcibly();
        }
    }
}
