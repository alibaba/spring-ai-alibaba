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

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemorySaverDefaultThreadTest {

	/**
	 * Formatted WARN messages logged by {@link MemorySaver}. The test classpath has both
	 * the Logback and the JUL SLF4J providers, so capture through whichever one SLF4J
	 * bound instead of assuming Logback.
	 */
	private final List<String> warnings = new CopyOnWriteArrayList<>();

	private Runnable stopCapturing;

	@BeforeEach
	void captureWarnings() {
		if (LoggerFactory.getLogger(MemorySaver.class) instanceof ch.qos.logback.classic.Logger logger) {
			AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
				@Override
				protected void append(ILoggingEvent event) {
					if (event.getLevel() == Level.WARN) {
						warnings.add(event.getFormattedMessage());
					}
				}
			};
			appender.start();
			logger.addAppender(appender);
			stopCapturing = () -> {
				logger.detachAppender(appender);
				appender.stop();
			};
		}
		else {
			java.util.logging.Logger logger = java.util.logging.Logger.getLogger(MemorySaver.class.getName());
			Handler handler = new Handler() {
				@Override
				public void publish(LogRecord record) {
					if (record.getLevel() == java.util.logging.Level.WARNING) {
						warnings.add(record.getMessage());
					}
				}

				@Override
				public void flush() {
				}

				@Override
				public void close() {
				}
			};
			logger.addHandler(handler);
			stopCapturing = () -> logger.removeHandler(handler);
		}
	}

	@AfterEach
	void stopCapturingWarnings() {
		stopCapturing.run();
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void callsWithoutThreadIdShareOneThreadAndAreReportedOnce(boolean managed) throws Exception {
		var saver = saver(managed);
		var first = RunnableConfig.builder().build();
		var second = RunnableConfig.builder().build();

		saver.put(first, checkpoint("first caller"));

		assertEquals("first caller", saver.get(second).orElseThrow().getState().get("owner"));
		assertEquals(1, saver.list(second).size());
		assertEquals(1, warnings.size());
		assertTrue(warnings.get(0).contains("'" + BaseCheckpointSaver.THREAD_ID_DEFAULT + "'"));
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void eachSaverReportsItsOwnDefaultThread(boolean managed) throws Exception {
		saver(managed).put(RunnableConfig.builder().build(), checkpoint("one"));
		saver(managed).put(RunnableConfig.builder().build(), checkpoint("two"));

		assertEquals(2, warnings.size());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void callsWithThreadIdAreNotReported(boolean managed) throws Exception {
		var saver = saver(managed);
		var alice = RunnableConfig.builder().threadId("alice").build();
		var bob = RunnableConfig.builder().threadId("bob").build();

		saver.put(alice, checkpoint("alice"));

		assertEquals("alice", saver.get(alice).orElseThrow().getState().get("owner"));
		assertTrue(saver.get(bob).isEmpty());
		assertTrue(saver.list(bob).isEmpty());
		saver.release(alice);
		assertTrue(warnings.isEmpty());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void graphRunsWithoutThreadIdAreReportedOnce(boolean managed) throws Exception {
		var graph = graph(saver(managed));

		graph.invoke(Map.of("input", "first"));
		graph.invoke(Map.of("input", "second"));

		assertEquals(1, warnings.size());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void graphRunsWithThreadIdAreNotReported(boolean managed) throws Exception {
		var graph = graph(saver(managed));

		graph.invoke(Map.of("input", "first"), RunnableConfig.builder().threadId("alice").build());
		graph.invoke(Map.of("input", "second"), RunnableConfig.builder().threadId("bob").build());

		assertTrue(warnings.isEmpty());
	}

	private static MemorySaver saver(boolean managed) {
		return MemorySaver.builder().managedCheckpoints(managed).build();
	}

	private static Checkpoint checkpoint(String owner) {
		return Checkpoint.builder().state(Map.of("owner", owner)).nodeId(START).nextNodeId(END).build();
	}

	private static CompiledGraph graph(MemorySaver saver) throws Exception {
		return new StateGraph(() -> Map.of("input", new ReplaceStrategy(), "output", new ReplaceStrategy()))
			.addNode("echo", node_async(state -> Map.of("output", state.value("input").orElseThrow())))
			.addEdge(START, "echo")
			.addEdge("echo", END)
			.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build()).build());
	}

}
