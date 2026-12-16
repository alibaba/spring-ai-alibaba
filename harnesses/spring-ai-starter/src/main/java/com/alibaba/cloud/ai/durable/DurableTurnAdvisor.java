package com.alibaba.cloud.ai.durable;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;

/**
 * Terminal call advisor. The remote Agent owns its history and invokes tools. Intentionally never
 * runs a second local tool loop after submission.
 */
public final class DurableTurnAdvisor implements CallAdvisor {
    public static final String SESSION = "saa.sessionId", REQUEST = "saa.requestId";
    private final AgentClient client;
    private final Duration timeout;

    public DurableTurnAdvisor(AgentClient client, Duration timeout) {
        this.client = client;
        this.timeout = timeout;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public String getName() {
        return "DurableTurn";
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest req, CallAdvisorChain chain) {
        var history = req.prompt().getInstructions();
        if (history.size() != 1
                || !(history.get(0) instanceof UserMessage user)
                || !user.getMedia().isEmpty())
            throw new IllegalArgumentException(
                    "Provide one text message. Set system instructions on the published Agent.");
        if (!(req.context().get(SESSION) instanceof String sid)
                || !(req.context().get(REQUEST) instanceof String rid))
            throw new IllegalArgumentException("Supply stable saa.sessionId and saa.requestId");
        try {
            var session = client.open(sid);
            var turn = session.submit(rid, user.getText());
            long start = System.nanoTime();
            do {
                var result = session.turn(turn);
                String state = result.path("status").asText();
                if (state.equals("succeeded")) {
                    var context = new HashMap<>(req.context());
                    context.put("saa.turnId", turn);
                    var answer =
                            AssistantMessage.builder()
                                    .content(result.path("output").asText())
                                    .build();
                    return new ChatClientResponse(
                            new ChatResponse(List.of(new Generation(answer))), context);
                }
                if (List.of("failed", "canceled", "interrupted", "paused").contains(state))
                    throw new IllegalStateException("Turn " + turn + " is " + state);
                Thread.sleep(200);
            } while (System.nanoTime() - start < timeout.toNanos());
            throw new IllegalStateException("Client wait expired. Reopen turn " + turn);
        } catch (IOException err) {
            throw new UncheckedIOException(err);
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Detached from session " + sid, err);
        }
    }
}
