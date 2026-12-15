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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@SpringBootTest(
        classes = GatewayApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(
        properties = {
            "managed-agents.control-plane-url=http://control:8080",
            "managed-agents.agent-service-url=http://agent-service:8084"
        })
class GatewayRouteTableTest {

    @Autowired RouteLocator routeLocator;

    @Test
    void durableSessionsUseAgentServiceAndInternalRolesStayPrivate() {
        for (String path :
                List.of("/v1/sessions", "/v1/sessions/s/requests", "/v1/sessions/s/events/stream"))
            StepVerifier.create(selected(MockServerHttpRequest.get(path)))
                    .expectNext("agent-session-lifecycle")
                    .verifyComplete();
        for (String path :
                List.of(
                        "/api/internal/runtime-sessions/s",
                        "/internal/durable/backend",
                        "/internal/platform/sessions/request"))
            StepVerifier.create(selected(MockServerHttpRequest.post(path)))
                    .expectNext("reject-internal")
                    .verifyComplete();
        StepVerifier.create(selected(MockServerHttpRequest.get("/api/agents")))
                .expectNext("control-api")
                .verifyComplete();
        StepVerifier.create(
                        selected(MockServerHttpRequest.post("/hooks/v1/automations/rule/trigger")))
                .expectNext("control-api")
                .verifyComplete();
        StepVerifier.create(routeLocator.getRoutes().map(Route::getId).collectList())
                .assertNext(
                        ids ->
                                assertThat(ids)
                                        .doesNotContain(
                                                "data-session-turn",
                                                "managed-tool-worker-workers",
                                                "data-environment-work"))
                .verifyComplete();
    }

    private Mono<String> selected(MockServerHttpRequest.BaseBuilder<?> request) {
        var exchange = MockServerWebExchange.from(request);
        return routeLocator
                .getRoutes()
                .filterWhen(route -> route.getPredicate().apply(exchange))
                .next()
                .map(Route::getId);
    }
}
