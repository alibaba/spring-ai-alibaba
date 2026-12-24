package com.alibaba.agentrt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public abstract class RecoveryExample {
    static final String SESSION = "workspace";
    static final String REQUEST = "inspect-1";
    static final String AGENT = "reviewer";
    static final String QUESTION = "Inspect the workspace";
    static final Set<String> EXECUTIONS = ConcurrentHashMap.newKeySet();

    abstract ManagedTurn start(AnnotationConfigApplicationContext context,
            LocalAppServer server, Path home, boolean resume) throws Exception;

    abstract String answer(AnnotationConfigApplicationContext context);

    static ObjectNode definition(String harness) {
        var definition = Wire.object().put("id", AGENT).put("version", "1")
                .put("harness", harness).put("stateVersion", "1").put("instructions", "Use inspect.");
        definition.putArray("tools").addObject().put("name", "inspect")
                .put("description", "Inspect the workspace")
                .put("approval", true).put("route", "local")
                .putObject("schema").put("type", "object");
        return definition;
    }

    static String inspect(String executionId, ObjectNode business, ObjectNode state) {
        if (!EXECUTIONS.add(executionId)) throw new IllegalStateException("Repeated execution id");
        state.put("lastExecutionId", executionId);
        return "checked " + business.path("project").asText("workspace");
    }

    static void properties(AnnotationConfigApplicationContext context, LocalAppServer server,
            String prefix, Map<String, Object> extra) {
        var sources = context.getEnvironment().getPropertySources();
        sources.addFirst(new MapPropertySource("runtime", Map.of(
                prefix + ".endpoint", server.endpoint(),
                prefix + ".token", server.userToken(),
                prefix + ".worker-token", server.workerToken(),
                prefix + ".agent-id", AGENT)));
        sources.addFirst(new MapPropertySource("application", extra));
    }

    final void run(String harness, String[] args) throws Exception {
        boolean resume = args[0].equals("resume");
        Path cli = Path.of(args[1]), home = Path.of(args[2]);
        try (var server = LocalAppServer.start(cli, home, definition(harness));
                var context = new AnnotationConfigApplicationContext()) {
            boolean spring = "spring-ai".equals(harness);
            var turn = start(context, server, home, resume);
            System.out.println("Turn " + turn.id());
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            int count = spring ? 1 : 2;
            var session = turn.session();
            while (session.snapshot().path("interactions").size() != count) {
                if (System.nanoTime() >= deadline)
                    throw new IllegalStateException("No approval request " + session.turn(turn.id()));
                Thread.sleep(100);
            }
            if (!EXECUTIONS.isEmpty()) throw new IllegalStateException("Approval bypassed");
            if (!resume) return;
            for (var item : session.snapshot().path("interactions"))
                session.approve(turn.id(), item.required("interactionId").asText(), true);
            var output = answer(context);
            System.out.println(output);
            if (!output.equals("done") || EXECUTIONS.size() != count
                    || session.snapshot().path("turns").size() != 1)
                throw new IllegalStateException("Unexpected result or duplicate request");
        }
    }
}
