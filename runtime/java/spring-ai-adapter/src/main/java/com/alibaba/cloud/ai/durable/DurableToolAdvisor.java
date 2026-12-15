package com.alibaba.cloud.ai.durable;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.ToolAdvisor;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

/** Leave the tool decision intact until the Runtime has persisted it and granted execution. */
final class DurableToolAdvisor implements ToolAdvisor, CallAdvisor, StreamAdvisor {
    public String getName() { return "DurableToolAdvisor"; }
    public int getOrder() { return Ordered.LOWEST_PRECEDENCE - 100; }

    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        return chain.nextCall(request);
    }

    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return chain.nextStream(request);
    }
}
