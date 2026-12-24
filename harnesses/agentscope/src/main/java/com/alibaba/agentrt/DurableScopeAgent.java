package com.alibaba.agentrt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.CallableAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;

/** Explicitly opt a native AgentScope user message into a published, versioned Agent. */
public record DurableScopeAgent(AgentClient client, String agentId, String version) {

    public Session session(String sessionId) { return new Session(sessionId); }

    public final class Session implements CallableAgent {
        private final String id;

        private Session(String id) { this.id = id; }

        /** Keep the original Msg id on retry. Never infer identity from text or model output. */
        public Mono<ManagedTurn> submit(Msg request, ObjectNode business) {
            return Mono.fromCallable(() -> {
                if (request.getRole() != MsgRole.USER || request.getContent().size() != 1
                        || !(request.getFirstContentBlock() instanceof TextBlock text))
                    throw new IllegalArgumentException("A single AgentScope user text block is required");
                return client.create(id, agentId, version, id)
                        .submitTurn(request.getId(), text.getText(), business);
            }).subscribeOn(Schedulers.boundedElastic());
        }

        @Override
        public Mono<Msg> call(List<Msg> messages) {
            if (messages.size() != 1)
                return Mono.error(new IllegalArgumentException("History belongs to the managed session"));
            return submit(messages.get(0), null).flatMap(turn -> Mono.create(sink -> {
                var listener = turn.follow(null, answer -> sink.success(
                        Msg.builderForRole(MsgRole.ASSISTANT)
                                .content(TextBlock.builder().text(answer).build())
                                .metadata(Map.of("turnId", turn.id())).build()), sink::error);
                sink.onDispose(() -> {
                    try {
                        listener.close();
                    } catch (Exception ex) {
                        throw new IllegalStateException("Could not detach " + turn.id(), ex);
                    }
                });
            }));
        }

        @Override
        public Mono<Msg> call(List<Msg> messages, Class<?> format) {
            return format == null ? call(messages)
                    : Mono.error(new UnsupportedOperationException("Publish structured output on the Agent"));
        }

        @Override
        public Mono<Msg> call(List<Msg> messages, JsonNode schema) {
            return schema == null ? call(messages)
                    : Mono.error(new UnsupportedOperationException("Publish structured output on the Agent"));
        }
    }
}
