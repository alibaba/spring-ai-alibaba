package com.alibaba.agentrt;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** A managed Codex loop calls a Java business tool after the user approves it. */
public final class CodexExample {
    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        var provider = Map.of("OPENAI_BASE_URL", env.get("OPENAI_BASE_URL"),
                "OPENAI_API_KEY", env.get("OPENAI_API_KEY"),
                "AGENTRT_MODEL", env.get("AGENTRT_MODEL"),
                "AGENTRT_CODEX_BIN", env.getOrDefault("AGENTRT_CODEX_BIN", "codex"));
        System.out.println(run(Path.of(args[0]), Path.of(args[1]), provider));
    }

    static String run(Path cli, Path home, Map<String, String> provider) throws Exception {
        var definition = Wire.object().put("id", "builder").put("harness", "codex")
                .put("version", "1").put("stateVersion", "1").put("instructions", "Use build.");
        var schema = definition.putArray("tools").addObject().put("name", "build")
                .put("description", "Build the project").put("route", "hands")
                .put("target", "java-tools").put("approval", true).putObject("schema").put("type", "object");
        schema.putObject("properties").putObject("project").put("type", "string");
        schema.putArray("required").add("project");
        var calls = new AtomicInteger();
        HandsWorker.Tool build = job -> {
            calls.incrementAndGet();
            return Wire.object().put("artifact", "artifact-" + job.args().required("project").asText());
        };
        try (var app = LocalAppServer.start(cli, home, 0, definition, provider);
                var hands = new HandsWorker(app.endpoint(), app::handsToken, home.resolve("hands.db"),
                        "project", null, Map.of("build", build)).start()) {
            var session = app.client().create("session", "builder", "Build");
            var turn = session.submitTurn("build-1", "Build demo with the build tool", null);
            long limit = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (session.snapshot().path("interactions").isEmpty()) {
                if (System.nanoTime() > limit) throw new IllegalStateException("Expected an approval request");
                Thread.sleep(100);
            }
            if (calls.get() != 0) throw new IllegalStateException("Unexpected execution before approval");
            // Only the read-only example tool is auto-approved here.
            var prompt = session.snapshot().at("/interactions/0");
            if (!"build".equals(prompt.path("name").asText())
                    || !"demo".equals(prompt.at("/args/project").asText()))
                throw new IllegalStateException("Unexpected tool request");
            session.approve(turn.id(), prompt.required("interactionId").asText(), true);
            var answer = turn.await(Duration.ofSeconds(45));
            if (calls.get() != 1) throw new IllegalStateException("Unexpected number of Java invocations");
            return answer;
        }
    }
}
