/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.agentrt.client;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Recompute the agentrt.context.v1 digest before sending any user-reviewed text to the destination. */
final class SessionTransfer {
    private static final JsonMapper CODEC =
            JsonMapper.builder()
                    .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
                    .build();

    private SessionTransfer() {}

    static ObjectNode confirmed(JsonNode preview, String digest) throws IOException {
        var context = preview.required("context").deepCopy();
        if (!"agentrt.context.v1".equals(context.path("format").asText()))
            throw new IllegalArgumentException("Unsupported context transfer format");
        // The context schema uses string scalars. Converting to maps sorts object properties
        // recursively while retaining the original Turn and resource order.
        byte[] canonical =
                CODEC.writeValueAsString(CODEC.convertValue(context, Object.class))
                        .getBytes(StandardCharsets.UTF_8);
        String actual;
        try {
            actual =
                    HexFormat.of()
                            .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        if (!actual.equals(digest) || !actual.equals(preview.path("digest").asText()))
            throw new IllegalArgumentException("Review and confirm the exact context digest");
        return CODEC.createObjectNode().put("confirmedDigest", actual).set("context", context);
    }

    static String importKey(String agentId, String requestId) {
        if (agentId == null
                || agentId.isBlank()
                || requestId == null
                || !requestId.matches("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,76}"))
            throw new IllegalArgumentException("Select an Agent and a valid transfer request ID");
        return "transfer-" + requestId;
    }
}
