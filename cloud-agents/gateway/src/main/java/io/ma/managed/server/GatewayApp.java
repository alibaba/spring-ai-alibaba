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

import java.time.Duration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.Bean;

/**
 * Public HTTP entry point. Agent Service owns session traffic including SSE. Control Plane
 * serves management APIs and the Console. Both upstreams enforce user permissions.
 */
@SpringBootApplication
public class GatewayApp {

    @Bean
    HttpClientCustomizer disableTransportRetries() {
        // Only SessionCreateRetryFilter can replay a write after a disconnect.
        // Docker service IPs can change on replacement. Bound stale DNS without
        // replaying an ambiguous write or interrupting an established SSE stream.
        return client ->
                client.disableRetry(true)
                        .resolver(
                                spec ->
                                        spec.cacheMaxTimeToLive(Duration.ofSeconds(5))
                                                .cacheNegativeTimeToLive(Duration.ZERO));
    }

    public static void main(String[] args) {
        SpringApplication.run(GatewayApp.class, args);
    }
}
