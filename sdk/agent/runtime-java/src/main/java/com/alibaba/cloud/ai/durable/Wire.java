package com.alibaba.cloud.ai.durable;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Set;

public final class Wire {
    public static final String VERSION = "saa.v1";
    public static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Set<String> FORBIDDEN = Set.of("constructor", "__proto__", "prototype");
    private static final BigDecimal MAX_INT = new BigDecimal("9007199254740991");

    private Wire() {}

    public static ObjectNode object() {
        return JSON.createObjectNode();
    }

    public static String encode(JsonNode data) throws IOException {
        return JSON.writeValueAsString(object().put("version", VERSION).set("data", data));
    }

    public static ObjectNode decode(String body) throws IOException {
        JsonNode root = JSON.readTree(body);
        if (root == null
                || root.size() != 2
                || !VERSION.equals(root.path("version").asText())
                || !(root.get("data") instanceof ObjectNode data)) {
            throw new IOException("Invalid protocol envelope");
        }
        validate(data, 1);
        return data;
    }

    public static void validate(JsonNode value, int depth) throws IOException {
        if (depth > 64) throw new IOException("JSON too deep");
        if (value.isNumber()) {
            BigDecimal decimal = value.decimalValue();
            if (decimal.abs().compareTo(MAX_INT) > 0
                    || decimal.compareTo(BigDecimal.valueOf(value.doubleValue())) != 0) {
                throw new IOException("Unsafe number, use a decimal string");
            }
        }
        if (value.isObject()) {
            for (String key : FORBIDDEN) {
                if (value.has(key)) throw new IOException("Reserved JSON key");
            }
        }
        for (JsonNode child : value) validate(child, depth + 1);
    }
}
