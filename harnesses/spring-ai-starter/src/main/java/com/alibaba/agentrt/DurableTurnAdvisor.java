package com.alibaba.agentrt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

/** Terminal front-door advisor. The Worker has a separate, provider-facing ChatClient. */
public final class DurableTurnAdvisor implements CallAdvisor, StreamAdvisor {
    public static final String SESSION = "agentrt.sessionId", REQUEST = "agentrt.requestId";
    public static final String BUSINESS = "agentrt.business", RECEIPT = "agentrt.receipt";
    public static final String TURN = "agentrt.turnId", PREVIEW = "agentrt.preview";
    private final AgentClient client;
    private final Duration timeout;
    private final String agentId;
    private final String version;

    public DurableTurnAdvisor(AgentClient client, Duration timeout) {
        this(client, timeout, null, null);
    }

    public DurableTurnAdvisor(AgentClient client, Duration timeout, String agentId, String version) {
        this.client = client;
        this.timeout = timeout;
        this.agentId = agentId;
        this.version = version;
    }

    @Override
    public int getOrder() { return Ordered.HIGHEST_PRECEDENCE; }

    @Override
    public String getName() { return "DurableTurn"; }

    @SuppressWarnings("unchecked")
    private ManagedTurn submit(ChatClientRequest req) throws IOException, InterruptedException {
        var history = req.prompt().getInstructions();
        if (history.size() != 1
                || !(history.get(0) instanceof UserMessage user)
                || !user.getMedia().isEmpty())
            throw new IllegalArgumentException(
                    "Provide one text message. Set system instructions on the published Agent.");
        if (!(req.context().get(SESSION) instanceof String sid) || sid.isBlank()
                || !(req.context().get(REQUEST) instanceof String rid) || rid.isBlank())
            throw new IllegalArgumentException("Supply stable agentrt.sessionId and agentrt.requestId");
        var business = req.context().get(BUSINESS);
        if (business != null && !(business instanceof ObjectNode))
            throw new IllegalArgumentException("agentrt.business requires a JSON ObjectNode");
        var receipt = req.context().get(RECEIPT);
        if (receipt != null && !(receipt instanceof Consumer<?>))
            throw new IllegalArgumentException("agentrt.receipt requires a Consumer<ManagedTurn>");
        var session = agentId == null ? client.open(sid) : client.create(sid, agentId, version, sid);
        var turn = session.submitTurn(rid, user.getText(), (ObjectNode) business);
        if (receipt != null) ((Consumer<ManagedTurn>) receipt).accept(turn);
        return turn;
    }

    private ChatClientResponse response(ChatClientRequest req, ManagedTurn turn, String text, Object preview) {
        var context = new HashMap<>(req.context());
        context.remove(BUSINESS);
        context.remove(RECEIPT);
        context.put(TURN, turn.id());
        if (preview != null) context.put(PREVIEW, preview);
        var answer = AssistantMessage.builder().content(text).build();
        return new ChatClientResponse(new ChatResponse(List.of(new Generation(answer))), context);
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest req, CallAdvisorChain chain) {
        try {
            var turn = submit(req);
            return response(req, turn, turn.await(timeout), null);
        } catch (IOException err) {
            throw new UncheckedIOException(err);
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Detached from session " + req.context().get(SESSION), err);
        }
    }

    /** Provisional text stays in the context. Only committed output enters content(). */
    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest req, StreamAdvisorChain chain) {
        return Mono.fromCallable(() -> submit(req)).subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(turn -> Flux.<ChatClientResponse>create(sink -> {
                    var subscription = turn.follow(
                            event -> sink.next(response(req, turn, "", event)),
                            answer -> {
                                sink.next(response(req, turn, answer, null));
                                sink.complete();
                            }, sink::error);
                    sink.onDispose(() -> {
                        try {
                            subscription.close();
                        } catch (Exception ex) {
                            throw new IllegalStateException("Failed to detach from " + turn.id(), ex);
                        }
                    });
                })).timeout(timeout);
    }
}
