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
package com.alibaba.cloud.ai.graph.checkpoint;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.StateGraph;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertSame;

class CheckpointDeltaRuleTest {

	@Test
	void customReducerSelectedByRuleCanReadItsOwnDelta() {
		var reducer = new CheckpointDeltaReducer() {

			@Override
			public String checkpointReducerId() {
				return "count";
			}

			@Override
			public Object apply(Object previous, Object input) {
				return (previous == null ? 0 : (Integer) previous) + (Integer) input;
			}

		};
		var rules = KeyStrategy.builder().addPrefixStrategy("total.", reducer).build().rules();
		var delta = new CheckpointDelta(StateGraph.DEFAULT_JACKSON_SERIALIZER, Set.of("total.a"), Map.of(), rules,
				Set.of());
		assertSame(reducer, delta.reader("total.a", delta.writer("total.a")));
	}

}
