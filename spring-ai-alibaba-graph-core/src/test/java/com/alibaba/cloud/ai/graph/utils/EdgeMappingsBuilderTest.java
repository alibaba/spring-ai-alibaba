/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.utils;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EdgeMappingsBuilderTest {

	@Test
	void builtMappingsDoNotChangeWhenTheBuilderIsReused() {
		EdgeMappings.Builder builder = EdgeMappings.builder().to("agent", "retry").toEND("done");
		Map<String, String> first = builder.build();

		builder.to("review", "escalate");
		Map<String, String> second = builder.build();

		assertEquals(Map.of("retry", "agent", "done", END), first);
		assertEquals(Map.of("retry", "agent", "done", END, "escalate", "review"), second);
	}

	@Test
	void builtMappingsKeepInsertionOrderAndStayUnmodifiable() {
		Map<String, String> mappings = EdgeMappings.builder().to("b").to("a").toEND().build();

		Map<String, String> expected = new LinkedHashMap<>();
		expected.put("b", "b");
		expected.put("a", "a");
		expected.put(END, END);
		assertEquals(expected, mappings);
		assertEquals(expected.keySet().stream().toList(), mappings.keySet().stream().toList());
		assertThrows(UnsupportedOperationException.class, () -> mappings.put("c", "c"));
	}

}
