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
package com.alibaba.cloud.ai.graph.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit tests for {@link McpNode} variable substitution.
 */
class McpNodeTest {

	private static OverAllState stateOf(Map<String, Object> entries) {
		OverAllState state = new OverAllState();
		entries.forEach((k, v) -> {
			state.registerKeyAndStrategy(k, new ReplaceStrategy());
			state.updateState(Map.of(k, v));
		});
		return state;
	}

	private static McpNode node() {
		return McpNode.builder().url("http://127.0.0.1:1").tool("search").build();
	}

	@Test
	void stateValuesWithDollarSignsAreInsertedLiterally() {
		OverAllState state = stateOf(Map.of("q", "costs $5", "r", "costs $10"));

		assertEquals("costs $5 / costs $10", node().replaceVariables("${q} / ${r}", state));
	}

	@Test
	void stateValuesWithBackslashesAreInsertedLiterally() {
		OverAllState state = stateOf(Map.of("path", "C:\\tmp\\new"));

		assertEquals("open C:\\tmp\\new", node().replaceVariables("open ${path}", state));
	}

	@Test
	void missingStateValuesBecomeEmpty() {
		OverAllState state = stateOf(Map.of("q", "weather"));

		assertEquals("weather in ", node().replaceVariables("${q} in ${city}", state));
	}

}
