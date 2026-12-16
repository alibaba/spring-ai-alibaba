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

import io.ma.managed.server.durable.ManagedStageTiming;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** Captures receipt before decoding and dispatching a user command. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
final class ManagedRequestArrival implements WebFilter {
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        var path = request.getPath().value();
        if (request.getMethod() != HttpMethod.POST
                || !path.startsWith("/v1/sessions/")
                || !path.endsWith("/requests")) return chain.filter(exchange);
        var event =
                ManagedStageTiming.start(
                        "service.arrival",
                        ManagedStageTiming.requestIdentity(
                                request.getHeaders().getFirst("Idempotency-Key")));
        return event == null
                ? chain.filter(exchange)
                : chain.filter(exchange).doFinally(signal -> event.close());
    }
}
