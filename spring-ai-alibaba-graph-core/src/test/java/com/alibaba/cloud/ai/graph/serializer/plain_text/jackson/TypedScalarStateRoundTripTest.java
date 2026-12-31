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

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * State values that Jackson's default typing writes as {@code [className, payload]} keep
 * their type in the result of a run and in a checkpoint.
 */
class TypedScalarStateRoundTripTest {

	enum Status {

		OPEN, CLOSED

	}

	enum Level {

		LOW {
			@Override
			int weight() {
				return 1;
			}
		};

		abstract int weight();

	}

	record Links(Map<String, List<String>> lists) {
	}

	private static Map<String, Object> values() {
		Map<String, Object> values = new HashMap<>();
		values.put("day", DayOfWeek.MONDAY);
		values.put("status", Status.CLOSED);
		values.put("level", Level.LOW);
		values.put("id", UUID.fromString("123e4567-e89b-12d3-a456-426614174000"));
		values.put("timeout", Duration.ofSeconds(30));
		values.put("date", LocalDate.of(2026, 12, 30));
		values.put("dateTime", LocalDateTime.of(2026, 12, 30, 8, 15, 30));
		values.put("created", new Date(1_700_000_000_000L));
		values.put("uri", URI.create("https://example.com/a?b=c"));
		values.put("locale", Locale.forLanguageTag("zh-CN"));
		values.put("tags", new LinkedHashSet<>(List.of("b", "a")));
		values.put("names", List.of("java.util.UUID", "x"));
		values.put("links", new Links(Map.of("uri", List.of("java.net.URI", "https://example.com"), "id",
				List.of("java.util.UUID", "123e4567-e89b-12d3-a456-426614174000"))));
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
	void runResultKeepsValueTypes() throws Exception {
		OverAllState state = graph(CompileConfig.builder().build()).invoke(Map.of()).orElseThrow();

		assertValues(state);
	}

	@Test
	void checkpointKeepsValueTypes() throws Exception {
		var saver = MemorySaver.builder().build();
		var graph = graph(CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build()).build());
		var config = RunnableConfig.builder().threadId("typed-values").build();
		graph.invoke(Map.of(), config);

		assertValues(graph.getState(config).state());
	}

	@Test
	void pairsNamingOtherClassesStayLists(@TempDir Path dir) throws Exception {
		var serializer = new SpringAIJacksonStateSerializer(OverAllState::new);
		Path file = dir.resolve("created-by-read");
		String json = "{\"file\":[\"java.io.FileOutputStream\"," + serializer.objectMapper().writeValueAsString(file.toString())
				+ "],\"object\":[\"java.lang.Object\",\"x\"],\"text\":[\"hello\",\"world\"]}";

		Map<String, Object> data = serializer.objectMapper().readValue(json, new TypeReference<Map<String, Object>>() {
		});

		assertAll(() -> assertEquals(List.of("java.io.FileOutputStream", file.toString()), data.get("file")),
				() -> assertEquals(List.of("java.lang.Object", "x"), data.get("object")),
				() -> assertEquals(List.of("hello", "world"), data.get("text")),
				() -> assertFalse(Files.exists(file), "reading state must not create files"));
	}

	private static void assertValues(OverAllState state) {
		List<Executable> checks = new ArrayList<>();
		values().forEach((key, expected) -> checks.add(() -> assertEquals(expected, state.value(key).orElse(null), key)));
		checks.add(() -> assertInstanceOf(Set.class, state.value("tags").orElseThrow()));
		checks.add(() -> assertEquals(List.of("b", "a"), List.copyOf((Collection<?>) state.value("tags").orElseThrow())));
		checks.add(() -> assertInstanceOf(List.class, state.value("names").orElseThrow()));
		assertAll(checks);
	}

}
