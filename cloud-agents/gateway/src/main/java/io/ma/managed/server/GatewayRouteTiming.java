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
package io.ma.managed.server;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.ConnectTimeoutException;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;
import jdk.jfr.Timestamp;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/** Optional per-route timing with distinct TCP connect and upstream response markers. */
@Component
final class GatewayRouteTiming implements GlobalFilter, Ordered, HttpClientCustomizer {
    private static final EventType TYPE = EventType.getEventType(ExchangeTiming.class);

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route == null
                || !"agent-session-lifecycle".equals(route.getId())
                || exchange.getRequest().getMethod() != HttpMethod.POST
                || !exchange.getRequest().getPath().value().endsWith("/requests"))
            return chain.filter(exchange);
        String parent = exchange.getRequest().getHeaders().getFirst("traceparent");
        if (parent == null
                || !parent.matches("00-(?!0{32}-)[0-9a-f]{32}-(?!0{16}-)[0-9a-f]{16}-0[01]")) {
            parent =
                    "00-"
                            + UUID.randomUUID().toString().replace("-", "")
                            + "-"
                            + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                            + "-01";
        }
        final String trace = parent;
        exchange.getResponse().getHeaders().set("traceparent", trace);
        var traced =
                exchange.mutate().request(r -> r.headers(h -> h.set("traceparent", trace))).build();
        if (!TYPE.isEnabled()) return chain.filter(traced);
        ExchangeTiming event = new ExchangeTiming();
        event.requestId = exchange.getRequest().getId();
        String key = exchange.getRequest().getHeaders().getFirst("Idempotency-Key");
        if (key != null && key.length() <= 256)
            event.identity =
                    UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
        event.begin();
        return chain.filter(traced)
                .doOnError(event::failed)
                .doFinally(
                        signal -> {
                            event.outcome = signal.name();
                            event.commit();
                        })
                .contextWrite(context -> context.put(ExchangeTiming.class, event));
    }

    @Override
    public HttpClient customize(HttpClient client) {
        return client.doOnChannelInit(
                        (observer, channel, address) -> {
                            ExchangeTiming timing =
                                    observer.currentContext()
                                            .getOrDefault(ExchangeTiming.class, null);
                            if (timing == null) return;
                            channel.pipeline()
                                    .addFirst(
                                            new ChannelOutboundHandlerAdapter() {
                                                @Override
                                                public void connect(
                                                        ChannelHandlerContext context,
                                                        SocketAddress remote,
                                                        SocketAddress local,
                                                        ChannelPromise promise) {
                                                    long started = System.nanoTime();
                                                    promise.addListener(
                                                            result -> {
                                                                timing.connectNanos +=
                                                                        System.nanoTime() - started;
                                                                timing.connectAttempts++;
                                                                if (!result.isSuccess())
                                                                    timing.failed(result.cause());
                                                            });
                                                    context.connect(remote, local, promise);
                                                }
                                            });
                        })
                .doOnRequest(
                        (request, connection) -> {
                            ExchangeTiming event =
                                    request.currentContextView()
                                            .getOrDefault(ExchangeTiming.class, null);
                            if (event != null) event.attachedAt = System.currentTimeMillis();
                        })
                .doAfterRequest(
                        (request, connection) -> {
                            ExchangeTiming event =
                                    request.currentContextView()
                                            .getOrDefault(ExchangeTiming.class, null);
                            if (event != null) event.sentAt = System.currentTimeMillis();
                        })
                .doOnResponse(
                        (response, connection) -> {
                            ExchangeTiming event =
                                    response.currentContextView()
                                            .getOrDefault(ExchangeTiming.class, null);
                            if (event != null) {
                                event.responseAt = System.currentTimeMillis();
                                event.upstreamStatus = response.status().code();
                            }
                        });
    }

    @Name("io.ma.GatewaySessionRoute")
    @Enabled(false)
    @StackTrace(false)
    private static final class ExchangeTiming extends Event {
        String identity;
        String requestId;
        String outcome;
        String failure;
        int upstreamStatus;
        volatile int connectAttempts;
        @Timespan volatile long connectNanos;

        @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
        volatile long attachedAt;

        @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
        volatile long sentAt;

        @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
        volatile long responseAt;

        void failed(Throwable error) {
            if (error == null) return;
            failure = error.getClass().getSimpleName();
            for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause())
                if (error instanceof ConnectTimeoutException) {
                    failure = "ConnectTimeoutException";
                    return;
                }
        }
    }
}
