package com.alibaba.cloud.ai.durable;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

class WireTest {
    @Test
    void vectors() throws Exception {
        for (var vector : Wire.JSON.readTree(Path.of("../../../conformance/runtime/wire.json").toFile())) {
            String body = vector.get(1).asText();
            if (vector.get(0).asBoolean()) assertDoesNotThrow(() -> Wire.decode(body));
            else assertThrows(IOException.class, () -> Wire.decode(body), body);
        }
    }
}
