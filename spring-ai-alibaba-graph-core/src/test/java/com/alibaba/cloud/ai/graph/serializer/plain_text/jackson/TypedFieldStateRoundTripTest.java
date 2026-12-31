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
package com.alibaba.cloud.ai.graph.serializer.plain_text.jackson;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A record or bean whose fields have a non-final type, such as {@code BigDecimal},
 * {@code Date} or {@code Number}, keeps its type in the result of a run and in a
 * checkpoint.
 */
class TypedFieldStateRoundTripTest {

	public record Order(String id, BigDecimal total, Date created) {
	}

	public record Measurement(String name, Number value) {
	}

	public record Plain(String id, int count) {
	}

	public static class Invoice {

		private String id;

		private BigDecimal amount;

		public Invoice() {
		}

		Invoice(String id, BigDecimal amount) {
			this.id = id;
			this.amount = amount;
		}

		public String getId() {
			return id;
		}

		public void setId(String id) {
			this.id = id;
		}

		public BigDecimal getAmount() {
			return amount;
		}

		public void setAmount(BigDecimal amount) {
			this.amount = amount;
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof Invoice other && Objects.equals(id, other.id) && Objects.equals(amount, other.amount);
		}

		@Override
		public int hashCode() {
			return Objects.hash(id, amount);
		}

	}

	public static final class Tagged {

		private String id;

		private BigDecimal amount;

		private final Map<String, Object> extra = new LinkedHashMap<>();

		public Tagged() {
		}

		Tagged(String id, BigDecimal amount, Map<String, Object> extra) {
			this.id = id;
			this.amount = amount;
			this.extra.putAll(extra);
		}

		public String getId() {
			return id;
		}

		public void setId(String id) {
			this.id = id;
		}

		public BigDecimal getAmount() {
			return amount;
		}

		public void setAmount(BigDecimal amount) {
			this.amount = amount;
		}

		@JsonAnyGetter
		public Map<String, Object> getExtra() {
			return extra;
		}

		@JsonAnySetter
		public void putExtra(String key, Object value) {
			extra.put(key, value);
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof Tagged other && Objects.equals(id, other.id) && Objects.equals(amount, other.amount)
					&& Objects.equals(extra, other.extra);
		}

		@Override
		public int hashCode() {
			return Objects.hash(id, amount, extra);
		}

		@Override
		public String toString() {
			return "Tagged[id=" + id + ", amount=" + amount + ", extra=" + extra + "]";
		}

	}

	private static Map<String, Object> values() {
		Map<String, Object> values = new HashMap<>();
		values.put("order", new Order("o1", new BigDecimal("12.5"), new Date(1_700_000_000_000L)));
		values.put("measurement", new Measurement("latency", 42L));
		values.put("invoice", new Invoice("i1", new BigDecimal("99.5")));
		values.put("plain", new Plain("p1", 3));
		return values;
	}

	private static CompiledGraph graph(CompileConfig compileConfig) throws Exception {
		return new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			values().keySet().forEach(key -> strategies.put(key, new ReplaceStrategy()));
			return strategies;
		}).addNode("node", node_async(state -> values()))
			.addEdge(START, "node")
			.addEdge("node", END)
			.compile(compileConfig);
	}

	@Test
	void runResultKeepsFieldTypes() throws Exception {
		OverAllState state = graph(CompileConfig.builder().build()).invoke(Map.of()).orElseThrow();

		assertValues(state);
	}

	@Test
	void checkpointKeepsFieldTypes() throws Exception {
		var saver = MemorySaver.builder().build();
		var graph = graph(CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build()).build());
		var config = RunnableConfig.builder().threadId("typed-fields").build();
		graph.invoke(Map.of(), config);

		assertValues(graph.getState(config).state());
	}

	@Test
	void secondReadOfTheSameTypeUsesTheCachedStrategy() throws Exception {
		var graph = graph(CompileConfig.builder().build());
		graph.invoke(Map.of());

		assertValues(graph.invoke(Map.of()).orElseThrow());
	}

	@Test
	void finalBeanWithAnySetterSurvivesRepeatedCopies() throws Exception {
		var serializer = new SpringAIJacksonStateSerializer(OverAllState::new);
		var tagged = new Tagged("t1", new BigDecimal("7.5"), Map.of("note", "kept"));

		Map<String, Object> once = serializer.dataFromBytes(serializer.dataToBytes(Map.of("tagged", tagged)));
		Map<String, Object> twice = serializer.dataFromBytes(serializer.dataToBytes(once));

		assertAll(() -> assertEquals(tagged, once.get("tagged")), () -> assertEquals(tagged, twice.get("tagged")));
	}

	private static void assertValues(OverAllState state) {
		List<Executable> checks = new ArrayList<>();
		values().forEach((key, expected) -> checks.add(() -> assertEquals(expected, state.value(key).orElse(null), key)));
		assertAll(checks);
	}

}
