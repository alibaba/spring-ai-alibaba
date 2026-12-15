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

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableProtocol;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackages = "io.ma.managed.server.agentservice.platform")
public class ManagedApiErrors {
    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden(SecurityException error) {
        return Map.of("error", "forbidden");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalid(IllegalArgumentException error) {
        return Map.of("error", "invalid_request");
    }

    @ExceptionHandler(DurableException.class)
    public ResponseEntity<Map<String, String>> durable(DurableException error) {
        var status =
                switch (error.code()) {
                    case NOT_FOUND -> HttpStatus.NOT_FOUND;
                    case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
                    case CURSOR_EXPIRED -> HttpStatus.GONE;
                    case INVALID, INCOMPATIBLE -> HttpStatus.BAD_REQUEST;
                    case CONFLICT, FENCED -> HttpStatus.CONFLICT;
                };
        return ResponseEntity.status(status)
                .body(
                        Map.of(
                                "version",
                                DurableProtocol.VERSION,
                                "code",
                                error.code().name(),
                                "message",
                                error.getMessage()));
    }
}
