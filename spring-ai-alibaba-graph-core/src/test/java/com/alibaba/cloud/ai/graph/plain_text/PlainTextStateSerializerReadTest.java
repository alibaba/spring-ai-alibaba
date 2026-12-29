/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.plain_text;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;

import java.io.StringReader;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code PlainTextStateSerializer.read(String)} and {@code read(Reader)} must accept the
 * JSON text that the serializer itself produces.
 */
class PlainTextStateSerializerReadTest {

	private final SpringAIJacksonStateSerializer serializer = new SpringAIJacksonStateSerializer(OverAllState::new,
			new ObjectMapper());

	@Test
	void readsStateFromJsonString() throws Exception {
		String json = serializer.objectMapper().writeValueAsString(Map.of("a", "b", "n", 42));

		OverAllState state = serializer.read(json);

		assertEquals("b", state.value("a").orElseThrow());
		assertEquals(42, state.value("n").orElseThrow());
	}

	@Test
	void readsStateFromReader() throws Exception {
		String json = serializer.objectMapper().writeValueAsString(Map.of("a", "b"));

		OverAllState state = serializer.read(new StringReader(json));

		assertEquals("b", state.value("a").orElseThrow());
	}

	@Test
	void readsJsonLongerThan64KiB() throws Exception {
		String big = "x".repeat(100_000);
		String json = serializer.objectMapper().writeValueAsString(Map.of("big", big));

		OverAllState state = serializer.read(json);

		assertEquals(big, state.value("big").orElseThrow());
	}

}
