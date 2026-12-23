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
package com.alibaba.cloud.ai.graph.checkpoint.savers;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionedMemorySaverTest {

	private final VersionedMemorySaver saver = VersionedMemorySaver.builder().build();

	private final RunnableConfig config = RunnableConfig.builder().threadId("workflow").build();

	@Test
	void onlyExplicitThreadIdsRequireAnExecutionLease() {
		assertFalse(saver.requiresExecutionLease(RunnableConfig.builder().build()));
		assertTrue(saver.requiresExecutionLease(config));
	}

	@Test
	void rejectsOverlappingTurnsBeforeNodeExecutionAndPreservesMessagesOnRetry() throws Exception {
		var entered = new CompletableFuture<Void>();
		var pending = new CompletableFuture<Map<String, Object>>();
		var calls = new CopyOnWriteArrayList<String>();
		var graph = new StateGraph(() -> Map.of("messages", new AppendStrategy())).addNode("append", (state, run) -> {
			String turn = state.<String>value("turn").orElseThrow();
			calls.add(turn);
			if ("first".equals(turn)) {
				entered.complete(null);
				return pending;
			}
			return CompletableFuture.completedFuture(Map.of("messages", List.of(turn)));
		})
			.addEdge(START, "append")
			.addEdge("append", END)
			.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build()).build());
		var timeout = Duration.ofSeconds(5);
		graph.stream(Map.of("turn", "seed"), config).blockLast(timeout);
		var first = graph.stream(Map.of("turn", "first"), config).last().toFuture();
		try {
			entered.get(5, TimeUnit.SECONDS);
			var conflict = assertThrows(IllegalStateException.class,
					() -> graph.stream(Map.of("turn", "second"), config).blockLast(timeout));
			assertTrue(conflict.getMessage().contains("already active for thread 'workflow'"));
			assertEquals(List.of("seed", "first"), calls);
			assertThrows(IllegalStateException.class, () -> saver.release(config));

			var other = RunnableConfig.builder().threadId("other").build();
			graph.stream(Map.of("turn", "independent"), other).blockLast(timeout);
			assertEquals(List.of("independent"), graph.getState(other).state().value("messages").orElseThrow());
		}
		finally {
			pending.complete(Map.of("messages", List.of("first")));
		}
		first.get(5, TimeUnit.SECONDS);
		graph.stream(Map.of("turn", "second"), config).blockLast(timeout);
		assertEquals(List.of("seed", "first", "second"),
				graph.getState(config).state().value("messages").orElseThrow());
	}

	@Test
	void cancellationReleasesTheThreadAndOnlyCompletedRunsCreateVersions() throws Exception {
		var pending = new CompletableFuture<Map<String, Object>>();
		var entered = new CompletableFuture<Void>();
		var graph = new StateGraph().addNode("work", (state, run) -> {
			if ("hold".equals(state.value("mode").orElseThrow())) {
				entered.complete(null);
				return pending;
			}
			return CompletableFuture.completedFuture(Map.of("done", true));
		})
			.addEdge(START, "work")
			.addEdge("work", END)
			.compile(CompileConfig.builder()
				.saverConfig(SaverConfig.builder().register(saver).build())
				.releaseThread(true)
				.build());

		var subscription = graph.stream(Map.of("mode", "hold"), config).subscribe();
		try {
			entered.get(5, TimeUnit.SECONDS);
		}
		finally {
			subscription.dispose();
		}
		assertTrue(saver.versionsByThreadId(config).isEmpty());
		graph.stream(Map.of("mode", "complete"), config).blockLast(Duration.ofSeconds(5));
		assertEquals(List.of(1), List.copyOf(saver.versionsByThreadId(config)));
		assertTrue(saver.getCheckpointsByVersion("workflow", 1)
			.stream()
			.anyMatch(checkpoint -> Boolean.TRUE.equals(checkpoint.getState().get("done"))));
	}

	@Test
	void listedVersionsDoNotChangeWhenAnotherVersionIsReleased() throws Exception {
		releaseVersion();
		var versions = saver.versionsByThreadId(config);

		releaseVersion();

		assertEquals(List.of(1), List.copyOf(versions));
		assertEquals(List.of(1, 2), List.copyOf(saver.versionsByThreadId(config)));
		assertEquals(Optional.of(2), saver.lastVersionByThreadId(config));
	}

	@Test
	void listedVersionsCannotRemoveSavedHistory() throws Exception {
		releaseVersion();
		var versions = saver.versionsByThreadId(config);

		assertThrows(UnsupportedOperationException.class, versions::clear);
		assertEquals(List.of(1), List.copyOf(saver.versionsByThreadId(config)));
		assertEquals(Optional.of(1), saver.lastVersionByThreadId(config));

		releaseVersion();
		assertEquals(Optional.of(2), saver.lastVersionByThreadId(config));
	}

	@Test
	void missingHistoryReturnsNoVersions() {
		assertEquals(List.of(), List.copyOf(saver.versionsByThreadId(config)));
		assertEquals(Optional.empty(), saver.lastVersionByThreadId(config));
	}

	private void releaseVersion() throws Exception {
		var checkpoint = Checkpoint.builder().nodeId("step").nextNodeId("end").state(Map.of()).build();
		saver.release(saver.put(config, checkpoint));
	}

}
