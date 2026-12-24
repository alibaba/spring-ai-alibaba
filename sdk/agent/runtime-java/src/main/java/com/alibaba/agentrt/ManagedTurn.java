package com.alibaba.agentrt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.function.Consumer;

/** A stable receipt. Closing an observer detaches that observer. Cancellation is explicit. */
public record ManagedTurn(AgentClient.Session session, String id) {
    private static final Set<String> STOPPED = Set.of("failed", "canceled", "interrupted", "paused");

    public ObjectNode cancel() throws IOException, InterruptedException {
        return session.cancel(id);
    }

    private String read() throws IOException, InterruptedException {
        var turn = session.turn(id);
        var state = turn.path("status").asText();
        if (STOPPED.contains(state)) throw new IllegalStateException("Turn " + id + " is " + state);
        return "succeeded".equals(state) ? turn.required("output").asText() : null;
    }

    public String await(Duration timeout) throws IOException, InterruptedException {
        long start = System.nanoTime();
        do {
            var answer = read();
            if (answer != null) return answer;
            Thread.sleep(200);
        } while (System.nanoTime() - start < timeout.toNanos());
        throw new IllegalStateException("Client wait expired. Reopen turn " + id);
    }

    /** Snapshot first closes the race with a fast or already completed Turn. */
    public AutoCloseable follow(Consumer<JsonNode> preview, Consumer<String> completed,
            Consumer<Throwable> failure) {
        return session.subscribeWhile(null, preview != null, event -> {
            String type = event.path("type").asText();
            boolean snapshot = "snapshot".equals(type);
            if (!snapshot && !id.equals(event.path("turnId").asText())) return true;
            if ("preview".equals(type)) {
                if (preview != null) preview.accept(event);
            } else if (snapshot || type.startsWith("turn.")) {
                var answer = read();
                if (answer != null) {
                    completed.accept(answer);
                    return false;
                }
            }
            return true;
        }, failure);
    }
}
