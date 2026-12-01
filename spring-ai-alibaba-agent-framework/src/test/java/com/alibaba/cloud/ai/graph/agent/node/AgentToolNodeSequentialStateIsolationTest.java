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
package com.alibaba.cloud.ai.graph.agent.node;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncCommandAction;
import com.alibaba.cloud.ai.graph.action.Command;
import com.alibaba.cloud.ai.graph.agent.tool.AsyncToolCallback;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointDeltaReducer;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointWrite;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.LocalCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.state.AppenderChannel;
import com.alibaba.cloud.ai.graph.state.RemoveByValue;
import com.alibaba.cloud.ai.graph.state.RemoveMessage;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;
import com.alibaba.cloud.ai.graph.state.SequentialUpdates;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_STATE_FOR_UPDATE_CONTEXT_KEY;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test for state isolation in sequential tool execution.
 *
 * <p>
 * This test validates the fix for the bug where a subsequent tool's timeout would clear
 * state updates from previously successful tools in sequential execution mode.
 * </p>
 *
 * <p>
 * Bug scenario before fix:
 * <ol>
 * <li>Tool1 executes successfully, writes {key1: value1} to shared map</li>
 * <li>Tool2 (async) times out</li>
 * <li>Timeout handler calls extraStateFromToolCall.clear() - cleared Tool1's data too</li>
 * <li>Final state merge lost Tool1's key1 update</li>
 * </ol>
 * </p>
 *
 * @author Claude
 * @since 1.0.0
 */
@DisplayName("AgentToolNode Sequential State Isolation Tests")
class AgentToolNodeSequentialStateIsolationTest {

	private static final String TOOL1_NAME = "successfulTool";

	private static final String TOOL2_NAME = "timeoutTool";

	private static final String TOOL1_STATE_KEY = "tool1_state_key";

	private static final String TOOL1_STATE_VALUE = "tool1_state_value";

	private AgentToolNode.Builder baseBuilder;

	@BeforeEach
	void setUp() {
		baseBuilder = AgentToolNode.builder()
			.agentName("test-agent")
			.toolExecutionTimeout(Duration.ofMillis(500)) // Short timeout for tests
			.toolExecutionExceptionProcessor(
					DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).build());
	}

	@Test
	@Timeout(value = 15, unit = TimeUnit.SECONDS)
	@DisplayName("Sequential execution: Tool1's state should be preserved when Tool2 times out")
	void testSequentialStateIsolationOnTimeout() throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(4);

		try {
			// Create tools where Tool1 succeeds and writes state, Tool2 times out
			ToolCallback tool1 = createStateWritingTool(TOOL1_NAME, TOOL1_STATE_KEY, TOOL1_STATE_VALUE);
			AsyncToolCallback tool2 = createTimeoutAsyncTool(TOOL2_NAME, Duration.ofSeconds(10)); // Will timeout

			AgentToolNode toolNode = baseBuilder.toolCallbacks(List.of(tool1, tool2))
				.parallelToolExecution(false) // Sequential mode
				.wrapSyncToolsAsAsync(true) // Enable async wrapping to trigger timeout handling
				.toolExecutionTimeout(Duration.ofMillis(200)) // Short timeout
				.build();

			// Create tool calls: Tool1 first, then Tool2
			AssistantMessage assistantMessage = createAssistantMessageWithToolCalls(
					createToolCall("call_1", TOOL1_NAME, "{}"), createToolCall("call_2", TOOL2_NAME, "{}"));

			OverAllState state = createStateWithMessages(assistantMessage);

			RunnableConfig config = RunnableConfig.builder()
				.threadId("test-thread")
				.addParallelNodeExecutor("_AGENT_TOOL_", executor)
				.build();

			// Execute the tools
			Map<String, Object> result = toolNode.apply(state, config);

			// Tool1's state update should be preserved even though Tool2 timed out
			assertThat(result).containsKey(TOOL1_STATE_KEY);
			assertThat(result.get(TOOL1_STATE_KEY)).isEqualTo(TOOL1_STATE_VALUE);

			// Verify messages were returned
			assertThat(result).containsKey("messages");
			ToolResponseMessage responseMessage = (ToolResponseMessage) result.get("messages");
			assertThat(responseMessage.getResponses()).hasSize(2);

			// Tool1 should succeed, Tool2 should have error
			assertThat(responseMessage.getResponses().get(0).responseData()).contains("Success");
			assertThat(responseMessage.getResponses().get(1).responseData()).contains("timed out");
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	@Timeout(value = 15, unit = TimeUnit.SECONDS)
	@DisplayName("Sequential execution: Multiple successful tools should all have their state preserved")
	void testSequentialMultipleSuccessfulToolsStatePreserved() throws Exception {
		// Create multiple tools that all succeed and write state
		String tool2StateKey = "tool2_state_key";
		String tool2StateValue = "tool2_state_value";

		ToolCallback tool1 = createStateWritingTool(TOOL1_NAME, TOOL1_STATE_KEY, TOOL1_STATE_VALUE);
		ToolCallback tool2 = createStateWritingTool("tool2", tool2StateKey, tool2StateValue);

		AgentToolNode toolNode = baseBuilder.toolCallbacks(List.of(tool1, tool2))
			.parallelToolExecution(false) // Sequential mode
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();

		// Create tool calls
		AssistantMessage assistantMessage = createAssistantMessageWithToolCalls(
				createToolCall("call_1", TOOL1_NAME, "{}"), createToolCall("call_2", "tool2", "{}"));

		OverAllState state = createStateWithMessages(assistantMessage);

		RunnableConfig config = RunnableConfig.builder().threadId("test-thread").build();

		// Execute
		Map<String, Object> result = toolNode.apply(state, config);

		// Both tools' state updates should be preserved
		assertThat(result).containsKey(TOOL1_STATE_KEY);
		assertThat(result.get(TOOL1_STATE_KEY)).isEqualTo(TOOL1_STATE_VALUE);
		assertThat(result).containsKey(tool2StateKey);
		assertThat(result.get(tool2StateKey)).isEqualTo(tool2StateValue);
	}

	@Test
	@Timeout(value = 15, unit = TimeUnit.SECONDS)
	@DisplayName("Sequential execution: State isolation should work with mixed sync/async tools")
	void testSequentialStateIsolationMixedTools() throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(4);

		try {
			// Tool1: sync tool that succeeds and writes state
			// Tool2: async tool that succeeds and writes state
			// Tool3: async tool that times out
			String tool2StateKey = "tool2_state_key";
			String tool2StateValue = "tool2_state_value";

			ToolCallback tool1 = createStateWritingTool(TOOL1_NAME, TOOL1_STATE_KEY, TOOL1_STATE_VALUE);
			AsyncToolCallback tool2 = createStateWritingAsyncTool("asyncSuccessTool", tool2StateKey, tool2StateValue);
			AsyncToolCallback tool3 = createTimeoutAsyncTool(TOOL2_NAME, Duration.ofSeconds(10));

			AgentToolNode toolNode = baseBuilder.toolCallbacks(List.of(tool1, tool2, tool3))
				.parallelToolExecution(false) // Sequential mode
				.wrapSyncToolsAsAsync(true)
				.toolExecutionTimeout(Duration.ofMillis(300))
				.build();

			AssistantMessage assistantMessage = createAssistantMessageWithToolCalls(
					createToolCall("call_1", TOOL1_NAME, "{}"), createToolCall("call_2", "asyncSuccessTool", "{}"),
					createToolCall("call_3", TOOL2_NAME, "{}"));

			OverAllState state = createStateWithMessages(assistantMessage);

			RunnableConfig config = RunnableConfig.builder()
				.threadId("test-thread")
				.addParallelNodeExecutor("_AGENT_TOOL_", executor)
				.build();

			Map<String, Object> result = toolNode.apply(state, config);

			// Both successful tools' state should be preserved
			assertThat(result).containsKey(TOOL1_STATE_KEY);
			assertThat(result.get(TOOL1_STATE_KEY)).isEqualTo(TOOL1_STATE_VALUE);
			assertThat(result).containsKey(tool2StateKey);
			assertThat(result.get(tool2StateKey)).isEqualTo(tool2StateValue);

			// Verify all responses are present
			ToolResponseMessage responseMessage = (ToolResponseMessage) result.get("messages");
			assertThat(responseMessage.getResponses()).hasSize(3);
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	@Timeout(value = 15, unit = TimeUnit.SECONDS)
	@DisplayName("Sequential execution: MARK_FOR_REMOVAL sentinel should not be consumed by APPEND KeyStrategy")
	void testSequentialMarkForRemovalSentinelPreservedOnAppendKey() throws Exception {
		ToolCallback appendTool = new StateWritingSyncTool("appendTool", "items", List.of("x"));
		ToolCallback removeTool = new StateWritingSyncTool("removeTool", "items", OverAllState.MARK_FOR_REMOVAL);

		AgentToolNode toolNode = baseBuilder.toolCallbacks(List.of(appendTool, removeTool))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();

		AssistantMessage assistantMessage = createAssistantMessageWithToolCalls(
				createToolCall("call_1", "appendTool", "{}"), createToolCall("call_2", "removeTool", "{}"));

		OverAllState state = createStateWithMessages(assistantMessage);
		state.registerKeyAndStrategy("items", KeyStrategy.APPEND);
		state.updateState(Map.of("items", List.of("initial")));

		RunnableConfig config = RunnableConfig.builder().threadId("test-thread").build();

		Map<String, Object> result = toolNode.apply(state, config);

		assertThat(result.get("items")).isSameAs(OverAllState.MARK_FOR_REMOVAL);
		state.updateState(result);
		assertThat(state.value("items")).isEmpty();
	}

	@Test
	@Timeout(value = 15, unit = TimeUnit.SECONDS)
	@DisplayName("Sequential execution: APPEND control directives (ReplaceAllWith, RemoveByValue, MARK_FOR_REMOVAL) survive folding")
	void testSequentialAppendDirectivesSurviveBatchFolding() throws Exception {
		RunnableConfig config = RunnableConfig.builder().threadId("test-thread").build();

		// 1. Append followed by ReplaceAllWith replaces pre-batch and batch items
		ToolCallback appendX = new StateWritingSyncTool("appendX", "items", List.of("x"));
		ToolCallback replaceY = new StateWritingSyncTool("replaceY", "items", ReplaceAllWith.of(List.of("y")));
		AgentToolNode replaceLastNode = baseBuilder.toolCallbacks(List.of(appendX, replaceY))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();
		OverAllState state1 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "appendX", "{}"), createToolCall("call_2", "replaceY", "{}")));
		state1.registerKeyAndStrategy("items", KeyStrategy.APPEND);
		state1.updateState(Map.of("items", List.of("old")));
		state1.updateState(replaceLastNode.apply(state1, config));
		assertThat(state1.value("items")).contains(List.of("y"));

		// 2. ReplaceAllWith followed by Append keeps replacement semantics and appends later item
		ToolCallback replaceX = new StateWritingSyncTool("replaceX", "items", ReplaceAllWith.of(List.of("x")));
		ToolCallback appendY = new StateWritingSyncTool("appendY", "items", List.of("y"));
		AgentToolNode replaceFirstNode = baseBuilder.toolCallbacks(List.of(replaceX, appendY))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();
		OverAllState state2 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "replaceX", "{}"), createToolCall("call_2", "appendY", "{}")));
		state2.registerKeyAndStrategy("items", KeyStrategy.APPEND);
		state2.updateState(Map.of("items", List.of("old")));
		state2.updateState(replaceFirstNode.apply(state2, config));
		assertThat(state2.value("items")).contains(List.of("x", "y"));

		// 3. MARK_FOR_REMOVAL followed by Append starts fresh without pre-batch items
		ToolCallback clearItems = new StateWritingSyncTool("clearItems", "items", OverAllState.MARK_FOR_REMOVAL);
		AgentToolNode clearThenAppendNode = baseBuilder.toolCallbacks(List.of(clearItems, appendY))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();
		OverAllState state3 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "clearItems", "{}"), createToolCall("call_2", "appendY", "{}")));
		state3.registerKeyAndStrategy("items", KeyStrategy.APPEND);
		state3.updateState(Map.of("items", List.of("old")));
		state3.updateState(clearThenAppendNode.apply(state3, config));
		assertThat(state3.value("items")).contains(List.of("y"));

		// 4. RemoveByValue removes pre-batch and in-batch items accurately
		ToolCallback appendXY = new StateWritingSyncTool("appendXY", "items", List.of("x", "y"));
		ToolCallback removeOld = new StateWritingSyncTool("removeOld", "items", RemoveByValue.of("old"));
		ToolCallback removeX = new StateWritingSyncTool("removeX", "items", RemoveByValue.of("x"));
		AgentToolNode removeNode = baseBuilder.toolCallbacks(List.of(appendXY, removeOld, removeX))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();
		OverAllState state4 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "appendXY", "{}"),
				createToolCall("call_2", "removeOld", "{}"),
				createToolCall("call_3", "removeX", "{}")));
		state4.registerKeyAndStrategy("items", KeyStrategy.APPEND);
		state4.updateState(Map.of("items", List.of("old", "keep")));
		state4.updateState(removeNode.apply(state4, config));
		assertThat(state4.value("items")).contains(List.of("keep", "y"));

		// 5. Intra-tool atomic [b, RemoveByValue(b)] keeps 'b' when no prior 'b' existed
		ToolCallback appendA = new StateWritingSyncTool("appendA", "items", List.of("a"));
		ToolCallback appendAndRemoveB = new StateWritingSyncTool("appendAndRemoveB", "items",
				List.of("b", RemoveByValue.of("b")));
		AgentToolNode atomicBatchNode = baseBuilder.toolCallbacks(List.of(appendA, appendAndRemoveB))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();
		OverAllState state5 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "appendA", "{}"), createToolCall("call_2", "appendAndRemoveB", "{}")));
		state5.registerKeyAndStrategy("items", KeyStrategy.APPEND);
		state5.updateState(atomicBatchNode.apply(state5, config));
		assertThat(state5.value("items")).contains(List.of("a", "b"));

		// 6. Non-associative custom KeyStrategy applies state-first without double-reducing
		ToolCallback writeA = new StateWritingSyncTool("writeA", "custom", "a");
		ToolCallback writeB = new StateWritingSyncTool("writeB", "custom", "b");
		AgentToolNode customStrategyNode = baseBuilder.toolCallbacks(List.of(writeA, writeB))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();
		OverAllState state6 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "writeA", "{}"), createToolCall("call_2", "writeB", "{}")));
		state6.registerKeyAndStrategy("custom", (oldVal, newVal) -> newVal + "-merged");
		state6.updateState(Map.of("custom", "init"));
		Map<String, Object> rawDelta = customStrategyNode.apply(state6, config);
		Map<String, Object> roundTrippedDelta = CheckpointWrite.decode(CheckpointWrite.encode(rawDelta));
		state6.updateState(roundTrippedDelta);
		assertThat(state6.value("custom")).contains("b-merged");

		// 7. StreamingOutput honors later ReplaceAllWith / RemoveByValue on SequentialUpdates("messages")
		Message msgA = new UserMessage("stale-A");
		Message msgB = new UserMessage("fresh-B");
		StateGraph replaceGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, ReplaceAllWith.of(List.of(msgB)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var replaceOutputs = replaceGraph.compile().stream(Map.of()).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> stepOutput = replaceOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(stepOutput.message()).isEqualTo(msgB);

		StateGraph removeAllGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, ReplaceAllWith.of(List.of()))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var removeOutputs = removeAllGraph.compile().stream(Map.of("messages", List.of(new UserMessage("prior"))))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> emptyStepOutput = removeOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(emptyStepOutput.message()).isNull();

		// 8. streamFromInitialNode uses OverAllState's active strategy & custom message reducers are not re-run
		Message identifiedA = UserMessage.builder().text("identified-A")
			.metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "id-x")).build();
		StateGraph overrideStrategyGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(identifiedA, new RemoveMessage("id-x"))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		OverAllState initialOverrideState = new OverAllState(new HashMap<>(Map.of("messages", new ArrayList<>())));
		initialOverrideState.registerKeyAndStrategy("messages", new MessageIdStrategy());
		var overrideOutputs = overrideStrategyGraph.compile()
			.streamFromInitialNode(initialOverrideState, config)
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> overrideStepOutput = overrideOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(overrideStepOutput.message()).isNull();

		AtomicInteger reducerInvocations = new AtomicInteger();
		KeyStrategy statefulMessageReducer = (oldVal, newVal) -> {
			reducerInvocations.incrementAndGet();
			if (oldVal == null && newVal instanceof List<?> seedList) {
				return new ArrayList<>(seedList);
			}
			List<Object> copy = new ArrayList<>((List<?>) oldVal);
			copy.add(newVal);
			return copy;
		};
		StateGraph customMessageReducerGraph = new StateGraph(() -> Map.of("messages", statefulMessageReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, msgB)))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var customReducerOutputs = customMessageReducerGraph.compile()
			.stream(Map.of("messages", new ArrayList<>(List.of(new UserMessage("seed")))))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> customReducerStepOutput = customReducerOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(customReducerStepOutput.message()).isEqualTo(msgB);
		// 1 call for initial seed + 2 calls for [msgA, msgB] during commit; 0 extra calls during buildNodeOutput
		assertThat(reducerInvocations).hasValue(3);

		// 9. Custom delegating APPEND reducer does not re-emit pre-existing message when batch adds and removes msgA
		Message oldSeed = new UserMessage("old-seed");
		KeyStrategy metricsAppendWrapper = (oldVal, newVal) -> KeyStrategy.APPEND.apply(oldVal, newVal);
		StateGraph cancelledCustomBatchGraph = new StateGraph(() -> Map.of("messages", metricsAppendWrapper))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, RemoveByValue.of(msgA))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var cancelledOutputs = cancelledCustomBatchGraph.compile()
			.stream(Map.of("messages", List.of(oldSeed)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> cancelledStepOutput = cancelledOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(cancelledStepOutput.message()).isNull();

		// 10. Overridden ReplaceStrategy subclass retains ordered updates
		KeyStrategy overriddenReplace = new ReplaceStrategy() {
			@Override
			public Object apply(Object oldVal, Object newVal) {
				return (oldVal == null ? "" : oldVal + "+") + newVal;
			}
		};
		OverAllState state10 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "writeA", "{}"), createToolCall("call_2", "writeB", "{}")));
		state10.registerKeyAndStrategy("custom", overriddenReplace);
		state10.updateState(customStrategyNode.apply(state10, config));
		assertThat(state10.value("custom")).contains("a+b");

		// 11. Prepending custom reducer preserves batch order (msgB over msgA) & excludes conditional edge SequentialUpdates
		Message edgeMsgC = new UserMessage("edge-C");
		Message edgeMsgD = new UserMessage("edge-D");
		KeyStrategy prependingReducer = (oldVal, newVal) -> {
			List<Object> base = oldVal instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
			if (newVal instanceof List<?> incoming) {
				base.addAll(0, incoming);
			}
			else if (newVal != null) {
				base.add(0, newVal);
			}
			return base;
		};
		AsyncCommandAction edgeWithMessageUpdate = (s, c) -> CompletableFuture.completedFuture(
				new Command(StateGraph.END, Map.of("messages", SequentialUpdates.of(List.of(edgeMsgC, edgeMsgD)))));
		StateGraph prependAndEdgeGraph = new StateGraph(() -> Map.of("messages", prependingReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, msgB)))))
			.addEdge(StateGraph.START, "step")
			.addConditionalEdges("step", edgeWithMessageUpdate, Map.of(StateGraph.END, StateGraph.END));
		var prependOutputs = prependAndEdgeGraph.compile()
			.stream(Map.of("messages", List.of(oldSeed)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> prependStepOutput = prependOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(prependStepOutput.message()).isEqualTo(msgB);

		// 12. First-write-wins custom reducer rejecting ReplaceAllWith does not emit pre-batch message (even when equal to msgB)
		KeyStrategy firstWriteWinsReducer = (oldVal, newVal) -> oldVal != null ? oldVal : newVal;
		StateGraph rejectedResetGraph = new StateGraph(() -> Map.of("messages", firstWriteWinsReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, ReplaceAllWith.of(List.of(msgB)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var rejectedResetOutputs = rejectedResetGraph.compile()
			.stream(Map.of("messages", List.of(msgB)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> rejectedResetStepOutput = rejectedResetOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(rejectedResetStepOutput.message()).isNull();

		// 13. Reducer-driven MARK_FOR_REMOVAL resets accumulator to null for subsequent sequential updates
		KeyStrategy deleteOnKeywordReducer = (oldVal, newVal) -> "delete".equals(newVal)
				? OverAllState.MARK_FOR_REMOVAL
				: (oldVal == null ? String.valueOf(newVal) : oldVal + ":" + newVal);
		ToolCallback deleteStep = new StateWritingSyncTool("deleteStep", "custom", "delete");
		ToolCallback nextStep = new StateWritingSyncTool("nextStep", "custom", "next");
		AgentToolNode deleteThenNextNode = baseBuilder.toolCallbacks(List.of(deleteStep, nextStep))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();
		OverAllState state13 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "deleteStep", "{}"), createToolCall("call_2", "nextStep", "{}")));
		state13.registerKeyAndStrategy("custom", deleteOnKeywordReducer);
		state13.updateState(Map.of("custom", "prior"));
		state13.updateState(deleteThenNextNode.apply(state13, config));
		assertThat(state13.value("custom")).contains("next");

		// 14. Appending duplicate msgA then removing old msgA from [msgA, oldSeed] preserves surviving new msgA
		StateGraph duplicateAppendRemoveGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, RemoveByValue.of(msgA))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var duplicateOutputs = duplicateAppendRemoveGraph.compile()
			.stream(Map.of("messages", List.of(msgA, oldSeed)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> duplicateStepOutput = duplicateOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(duplicateStepOutput.message()).isEqualTo(msgA);

		// 15. Append-then-reverse custom reducer preserves old provenance and emits newest batch message
		Message oldSeed2 = new UserMessage("old-seed-2");
		KeyStrategy appendThenReverseReducer = (oldVal, newVal) -> {
			List<Object> list = oldVal instanceof List<?> existing ? new ArrayList<>(existing) : new ArrayList<>();
			if (newVal instanceof List<?> incoming) {
				list.addAll(incoming);
			}
			else if (newVal != null) {
				list.add(newVal);
			}
			Collections.reverse(list);
			return list;
		};
		StateGraph reverseGraph = new StateGraph(() -> Map.of("messages", appendThenReverseReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, msgB)))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var reverseOutputs = reverseGraph.compile()
			.stream(Map.of("messages", List.of(oldSeed, oldSeed2)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> reverseStepOutput = reverseOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(reverseStepOutput.message()).isEqualTo(msgB);

		// 16. Reusing the same SequentialUpdates instance across node and conditional edge preserves node's first commit
		Message identifiedB = UserMessage.builder().text("identified-B")
			.metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "id-b")).build();
		SequentialUpdates sharedBatch = SequentialUpdates.of(List.of(identifiedA, identifiedB));
		AsyncCommandAction reusingEdge = (s, c) -> CompletableFuture.completedFuture(
				new Command(StateGraph.END, Map.of("messages", sharedBatch)));
		StateGraph sharedBatchGraph = new StateGraph(() -> Map.of("messages", new MessageIdStrategy()))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", sharedBatch)))
			.addEdge(StateGraph.START, "step")
			.addConditionalEdges("step", reusingEdge, Map.of(StateGraph.END, StateGraph.END));
		var sharedBatchOutputs = sharedBatchGraph.compile()
			.stream(Map.of("messages", List.of(oldSeed)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> sharedBatchStepOutput = sharedBatchOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(sharedBatchStepOutput.message()).isEqualTo(identifiedB);

		// 17. Partially transformed ReplaceAllWith([msgA, msgB]) -> [msgA, transformedB] emits transformedB
		Message transformedB = new UserMessage("transformed-B");
		KeyStrategy partialTransformResetReducer = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?> replace) {
				return replace.newValues().stream()
					.map(item -> msgB.equals(item) ? transformedB : item)
					.toList();
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph partialTransformGraph = new StateGraph(() -> Map.of("messages", partialTransformResetReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(oldSeed, ReplaceAllWith.of(List.of(msgA, msgB)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var partialTransformOutputs = partialTransformGraph.compile()
			.stream(Map.of("messages", List.of(oldSeed2)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> partialTransformStepOutput = partialTransformOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(partialTransformStepOutput.message()).isEqualTo(transformedB);

		// 18. Bounded-window reducer appending duplicate msgA while trimming [msgA, oldSeed, oldSeed2] -> [oldSeed2, msgA] emits msgA
		KeyStrategy retainLastTwoOnMessageReducer = (oldVal, newVal) -> {
			if ("noop".equals(newVal)) {
				return oldVal;
			}
			if (oldVal == null && newVal instanceof List<?> seed) {
				return new ArrayList<>(seed);
			}
			List<Object> combined = new ArrayList<>(oldVal instanceof List<?> list ? list : List.of());
			if (newVal instanceof List<?> incoming) {
				combined.addAll(incoming);
			}
			else if (newVal != null) {
				combined.add(newVal);
			}
			return combined.size() <= 2 ? combined : new ArrayList<>(combined.subList(combined.size() - 2, combined.size()));
		};
		StateGraph boundedWindowGraph = new StateGraph(() -> Map.of("messages", retainLastTwoOnMessageReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(msgA, "noop")))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var boundedOutputs = boundedWindowGraph.compile()
			.stream(Map.of("messages", List.of(msgA, oldSeed, oldSeed2)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> boundedStepOutput = boundedOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(boundedStepOutput.message()).isEqualTo(msgA);

		// 19. Expanding reset ReplaceAllWith([msgA]) -> [transformedB, edgeMsgC] emits final generated message edgeMsgC
		KeyStrategy expandingResetReducer = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?>) {
				return List.of(transformedB, edgeMsgC);
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph expandingResetGraph = new StateGraph(() -> Map.of("messages", expandingResetReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(oldSeed, ReplaceAllWith.of(List.of(msgA)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var expandingOutputs = expandingResetGraph.compile()
			.stream(Map.of()).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> expandingStepOutput = expandingOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(expandingStepOutput.message()).isEqualTo(edgeMsgC);

		// 20. Reusing same SequentialUpdates across node1 -> conditional edge -> node2 attributes node2's own commit
		KeyStrategy historyDependentReducer = (oldVal, newVal) -> {
			List<Object> base = new ArrayList<>(oldVal instanceof List<?> list ? list : List.of());
			if ("emit".equals(newVal)) {
				base.add(new UserMessage("step-" + (base.size() + 1)));
			}
			return base;
		};
		SequentialUpdates sharedEmitBatch = SequentialUpdates.of(List.of("noop", "emit"));
		AsyncCommandAction edgeToNode2WithSharedBatch = (s, c) -> CompletableFuture.completedFuture(
				new Command("node2", Map.of("messages", sharedEmitBatch)));
		StateGraph twoNodeSharedBatchGraph = new StateGraph(() -> Map.of("messages", historyDependentReducer))
			.addNode("node1", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", sharedEmitBatch)))
			.addNode("node2", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", sharedEmitBatch)))
			.addEdge(StateGraph.START, "node1")
			.addConditionalEdges("node1", edgeToNode2WithSharedBatch, Map.of("node2", "node2"))
			.addEdge("node2", StateGraph.END);
		var twoNodeOutputs = twoNodeSharedBatchGraph.compile()
			.stream(Map.of()).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> node1Out = twoNodeOutputs.stream()
			.filter(o -> "node1".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		StreamingOutput<?> node2Out = twoNodeOutputs.stream()
			.filter(o -> "node2".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(node1Out.message().getText()).isEqualTo("step-1");
		assertThat(node2Out.message().getText()).isEqualTo("step-3");

		// 21. Single APPEND step [msgA, RemoveByValue(msgA)] against history [msgA] still attributes surviving msgA
		StateGraph atomicSelfReplaceGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(msgA, RemoveByValue.of(msgA)), List.of())))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var atomicSelfOutputs = atomicSelfReplaceGraph.compile()
			.stream(Map.of("messages", List.of(msgA)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> atomicSelfStepOutput = atomicSelfOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(atomicSelfStepOutput.message()).isEqualTo(msgA);

		// 22. Expanding reset ReplaceAllWith([msgA, msgB]) -> [edgeMsgC, msgA, msgB] emits msgB (committed tail)
		KeyStrategy prependingHeaderResetReducer = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?> replace) {
				List<Object> out = new ArrayList<>();
				out.add(edgeMsgC);
				out.addAll(replace.newValues());
				return out;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph headerResetGraph = new StateGraph(() -> Map.of("messages", prependingHeaderResetReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(oldSeed, ReplaceAllWith.of(List.of(msgA, msgB)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var headerResetOutputs = headerResetGraph.compile()
			.stream(Map.of()).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> headerResetStepOutput = headerResetOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(headerResetStepOutput.message()).isEqualTo(msgB);

		// 23. Appending msgA then [msgB, msgA, RemoveByValue(msgA)] removes old msgA and emits surviving tail msgA
		StateGraph siblingRemoveReappendGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(msgA), List.of(msgB, msgA, RemoveByValue.of(msgA)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var siblingRemoveOutputs = siblingRemoveReappendGraph.compile()
			.stream(Map.of()).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> siblingRemoveStepOutput = siblingRemoveOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(siblingRemoveStepOutput.message()).isEqualTo(msgA);

		// 24. Non-reset expanding reducer [msgA, msgB] -> [transformedB, edgeMsgC, msgB] followed by RemoveByValue(msgB) emits edgeMsgC
		KeyStrategy nonResetExpandingReducer = (oldVal, newVal) -> {
			if (newVal instanceof List<?> incoming && incoming.equals(List.of(msgA, msgB))) {
				List<Object> base = new ArrayList<>(oldVal instanceof List<?> list ? list : List.of());
				base.add(transformedB);
				base.add(edgeMsgC);
				base.add(msgB);
				return base;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph nonResetExpandGraph = new StateGraph(() -> Map.of("messages", nonResetExpandingReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(msgA, msgB), RemoveByValue.of(msgB))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var nonResetExpandOutputs = nonResetExpandGraph.compile()
			.stream(Map.of("messages", List.of(oldSeed)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> nonResetExpandStepOutput = nonResetExpandOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(nonResetExpandStepOutput.message()).isEqualTo(edgeMsgC);

		// 25. Array-valued Object[] step [msgA, RemoveByValue(msgA)] against history [msgA] attributes surviving msgA
		StateGraph arrayStepGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							new Object[] { msgA, RemoveByValue.of(msgA) }, new Object[0])))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var arrayStepOutputs = arrayStepGraph.compile()
			.stream(Map.of("messages", List.of(msgA)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> arrayStepOutput = arrayStepOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(arrayStepOutput.message()).isEqualTo(msgA);

		// 26. Accepted equal-value ReplaceAllWith([msgA2]) emits msgA2, while copying first-write-wins reducer emits null
		Message msgA2 = new UserMessage(msgA.getText());
		StateGraph equalResetAcceptedGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(List.of(), ReplaceAllWith.of(List.of(msgA2)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var equalResetAcceptedOutputs = equalResetAcceptedGraph.compile()
			.stream(Map.of("messages", List.of(msgA)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> equalResetAcceptedOutput = equalResetAcceptedOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(equalResetAcceptedOutput.message()).isSameAs(msgA2);

		KeyStrategy copyingFirstWriteWinsReducer = (oldVal, newVal) -> oldVal != null
				? new ArrayList<>((List<?>) oldVal) : new ArrayList<>((List<?>) newVal);
		StateGraph equalResetRejectedGraph = new StateGraph(() -> Map.of("messages", copyingFirstWriteWinsReducer))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(List.of(), ReplaceAllWith.of(List.of(msgA2)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var equalResetRejectedOutputs = equalResetRejectedGraph.compile()
			.stream(Map.of("messages", List.of(msgA)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> equalResetRejectedOutput = equalResetRejectedOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(equalResetRejectedOutput.message()).isNull();

		// 27. MessageIdStrategy ReplaceAllWith([A1, C, A2]) and same-ref [A1, C, A1] attribute the final surviving A
		Message identifiedA1 = UserMessage.builder().text("identified-dup")
			.metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "id-dup")).build();
		Message identifiedA2 = UserMessage.builder().text("identified-dup")
			.metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "id-dup")).build();
		Message identifiedC = UserMessage.builder().text("identified-C")
			.metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "id-c")).build();
		StateGraph idResetDistinctRefGraph = new StateGraph(() -> Map.of("messages", new MessageIdStrategy()))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(), ReplaceAllWith.of(List.of(identifiedA1, identifiedC, identifiedA2)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var idResetDistinctOutputs = idResetDistinctRefGraph.compile()
			.stream(Map.of()).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> idResetDistinctOutput = idResetDistinctOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(idResetDistinctOutput.message()).isSameAs(identifiedA2);

		StateGraph idResetSameRefGraph = new StateGraph(() -> Map.of("messages", new MessageIdStrategy()))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(), ReplaceAllWith.of(List.of(identifiedA1, identifiedC, identifiedA1)))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var idResetSameOutputs = idResetSameRefGraph.compile()
			.stream(Map.of()).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> idResetSameOutput = idResetSameOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(idResetSameOutput.message()).isSameAs(identifiedA1);

		// 28. AppendStrategy(false) excludes rejected duplicates from duplicate refresh
		StateGraph distinctReplaceGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(msgA, msgB, RemoveByValue.of(msgA)), List.of())))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var distinctReplaceOutputs = distinctReplaceGraph.compile()
			.stream(Map.of("messages", List.of(msgA, msgB)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> distinctReplaceOutput = distinctReplaceOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(distinctReplaceOutput.message()).isEqualTo(msgA);

		StateGraph distinctRejectedBothGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(msgA, msgB, RemoveByValue.of(msgA)), List.of())))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var distinctRejectedBothOutputs = distinctRejectedBothGraph.compile()
			.stream(Map.of("messages", List.of(msgA, msgB, msgA)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> distinctRejectedBothOutput = distinctRejectedBothOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(distinctRejectedBothOutput.message()).isNull();

		// 29. Custom one-shot RemoveIdentifier is never invoked a second time by provenance tracking
		AtomicInteger oneShotCallsEqual = new AtomicInteger();
		AppenderChannel.RemoveIdentifier<Object> oneShotRemoveAEqual = (element, atIndex) -> {
			if (oneShotCallsEqual.getAndIncrement() > 0) {
				throw new IllegalStateException("One-shot RemoveIdentifier invoked more than once");
			}
			return msgA.equals(element) ? 0 : 1;
		};
		StateGraph oneShotEqualGraph = new StateGraph(() -> Map.of("messages", KeyStrategy.APPEND))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(msgA, oneShotRemoveAEqual), List.of())))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var oneShotEqualOutputs = oneShotEqualGraph.compile()
			.stream(Map.of("messages", List.of(msgA)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> oneShotEqualOutput = oneShotEqualOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(oneShotEqualOutput.message()).isEqualTo(msgA);
		assertThat(oneShotCallsEqual).hasValue(1);

		AtomicInteger oneShotCallsDistinct = new AtomicInteger();
		AppenderChannel.RemoveIdentifier<Object> oneShotRemoveADistinct = (element, atIndex) -> {
			if (oneShotCallsDistinct.getAndIncrement() > 0) {
				throw new IllegalStateException("One-shot RemoveIdentifier invoked more than once");
			}
			return msgA.equals(element) ? 0 : 1;
		};
		StateGraph oneShotDistinctGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(
							List.of(msgA, msgB, oneShotRemoveADistinct), List.of())))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var oneShotDistinctOutputs = oneShotDistinctGraph.compile()
			.stream(Map.of("messages", List.of(msgA, msgB)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> oneShotDistinctOutput = oneShotDistinctOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(oneShotDistinctOutput.message()).isEqualTo(msgA);
		assertThat(oneShotCallsDistinct).hasValue(1);

		// 30. Nested SequentialUpdates are flattened across append/of and executed in order by sequential AgentToolNode
		SequentialUpdates nestedInner = SequentialUpdates.of(List.of(List.of("b"), ReplaceAllWith.of(List.of("c"))));
		SequentialUpdates appendedFlat = SequentialUpdates.append(List.of("a"), nestedInner);
		assertThat(appendedFlat.updates()).noneMatch(SequentialUpdates.class::isInstance);
		assertThat(SequentialUpdates.of(List.of(appendedFlat, List.of("d"))).updates())
			.noneMatch(SequentialUpdates.class::isInstance);

		ToolCallback writeListA = new StateWritingSyncTool("writeListA", "items", List.of("a"));
		ToolCallback writeNestedReplace = new StateWritingSyncTool("writeNestedReplace", "items", nestedInner);
		AgentToolNode nestedSequentialNode = baseBuilder.toolCallbacks(List.of(writeListA, writeNestedReplace))
			.parallelToolExecution(false)
			.toolExecutionTimeout(Duration.ofSeconds(30))
			.build();
		OverAllState state30 = createStateWithMessages(createAssistantMessageWithToolCalls(
				createToolCall("call_1", "writeListA", "{}"),
				createToolCall("call_2", "writeNestedReplace", "{}")));
		state30.registerKeyAndStrategy("items", KeyStrategy.APPEND);
		state30.updateState(nestedSequentialNode.apply(state30, config));
		assertThat(state30.value("items")).contains(List.of("c"));

		// 31. Equal MessageId replacements attribute the newer update while AppendStrategy(false) ignores rejected duplicates
		StateGraph idTwoStepGraph = new StateGraph(() -> Map.of("messages", new MessageIdStrategy()))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB), List.of(identifiedA2))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var idTwoStepOutputs = idTwoStepGraph.compile()
			.stream(Map.of("messages", List.of(identifiedA1)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> idTwoStepOutput = idTwoStepOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(idTwoStepOutput.message()).isSameAs(identifiedA2);

		StateGraph idSingleReplaceGraph = new StateGraph(() -> Map.of("messages", new MessageIdStrategy()))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(List.of(), List.of(identifiedA2))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var idSingleReplaceOutputs = idSingleReplaceGraph.compile()
			.stream(Map.of("messages", List.of(identifiedA1)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> idSingleReplaceOutput = idSingleReplaceOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(idSingleReplaceOutput.message()).isSameAs(identifiedA2);

		StateGraph idSingleStepBatchGraph = new StateGraph(() -> Map.of("messages", new MessageIdStrategy()))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB, identifiedA2), List.of())))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var idSingleStepBatchOutputs = idSingleStepBatchGraph.compile()
			.stream(Map.of("messages", List.of(identifiedA1)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> idSingleStepBatchOutput = idSingleStepBatchOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(idSingleStepBatchOutput.message()).isSameAs(identifiedA2);

		StateGraph idSameRefTwoStepGraph = new StateGraph(() -> Map.of("messages", new MessageIdStrategy()))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB), List.of(identifiedA1))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var idSameRefTwoStepOutputs = idSameRefTwoStepGraph.compile()
			.stream(Map.of("messages", List.of(identifiedA1)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> idSameRefTwoStepOutput = idSameRefTwoStepOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(idSameRefTwoStepOutput.message()).isSameAs(identifiedA1);

		StateGraph distinctIgnoreEqualDupGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(
					Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB), List.of(identifiedA2))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var distinctIgnoreDupOutputs = distinctIgnoreEqualDupGraph.compile()
			.stream(Map.of("messages", List.of(identifiedA1)))
			.collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> distinctIgnoreDupOutput = distinctIgnoreDupOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o).findFirst().orElseThrow();
		assertThat(distinctIgnoreDupOutput.message()).isEqualTo(msgB);
	}

	@Test
	@DisplayName("32. Sequential messages in VALUES mode should preserve checkpoint deltas")
	void testSequentialMessagesPreserveCheckpointDeltasInValuesMode() throws Exception {
		MemorySaver saver = MemorySaver.builder().managedCheckpoints(true).build();
		LocalCheckpointBlobStore blobStore = saver.checkpointBlobStore("seq-msg-delta");
		CompileConfig compileConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.checkpointBlobStore(blobStore)
			.externalizeCheckpointKeys("messages")
			.checkpointDeltaKeys("messages")
			.build();

		UserMessage old1 = new UserMessage("old-1");
		AssistantMessage old2 = new AssistantMessage("old-2");
		AssistantMessage msgA = new AssistantMessage("delta-a");
		AssistantMessage msgB = new AssistantMessage("delta-b");

		StateGraph graph = new StateGraph(() -> Map.of("messages", new AppendStrategy()))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(old1, old2))))
			.addNode("batch",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA), List.of(msgB))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "batch")
			.addEdge("batch", StateGraph.END);

		CompiledGraph compiled = graph.compile(compileConfig);
		RunnableConfig runConfig = RunnableConfig.builder()
			.threadId("seq-delta-messages")
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		var outputs = compiled.stream(Map.of(), runConfig).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> batchOutput = outputs.stream()
			.filter(o -> "batch".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(batchOutput.message()).isEqualTo(msgB);

		Checkpoint latestCheckpoint = saver.get(runConfig).orElseThrow();
		Map<String, String> messageRef = latestCheckpoint.externalValues().get("messages");
		assertThat(messageRef).isNotNull();
		assertThat(messageRef.get("codec")).startsWith("reducer-delta-v1:");

		CompiledGraph reloaded = graph.compile(compileConfig);
		@SuppressWarnings("unchecked")
		List<Message> replayed = (List<Message>) reloaded.getState(runConfig).state().value("messages").orElseThrow();
		assertThat(replayed).containsExactly(old1, old2, msgA, msgB);
	}

	@Test
	@DisplayName("33. Delta-backed reducers returning MARK_FOR_REMOVAL should remove key cleanly")
	void testDeltaBackedReducerRemovalSentinelRemovedFromSequentialAndSingleUpdates() throws Exception {
		MemorySaver saver = MemorySaver.builder().managedCheckpoints(true).build();
		LocalCheckpointBlobStore blobStore = saver.checkpointBlobStore("delta-sentinel-remove");
		CompileConfig compileConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.checkpointBlobStore(blobStore)
			.externalizeCheckpointKeys("custom")
			.checkpointDeltaKeys("custom")
			.build();

		SentinelRemovingReducer reducer = new SentinelRemovingReducer();

		// (a) Removal followed by another step in one SequentialUpdates batch
		StateGraph seqThenUpdateGraph = new StateGraph(() -> Map.of("custom", reducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("custom", "seed")))
			.addNode("batch",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("custom", SequentialUpdates.of(List.of("delete", "after")))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "batch")
			.addEdge("batch", StateGraph.END);

		RunnableConfig runA = RunnableConfig.builder().threadId("delta-sentinel-a").build();
		CompiledGraph compiledA = seqThenUpdateGraph.compile(compileConfig);
		OverAllState finalStateA = compiledA.invoke(Map.of(), runA).orElseThrow();
		assertThat(finalStateA.value("custom")).contains("after");
		assertThat(seqThenUpdateGraph.compile(compileConfig).getState(runA).state().value("custom")).contains("after");

		// (b) Terminal MARK_FOR_REMOVAL step in SequentialUpdates removes key and checkpoint entry
		StateGraph seqTerminalRemovalGraph = new StateGraph(() -> Map.of("custom", reducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("custom", "seed")))
			.addNode("batch",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("custom", SequentialUpdates.of(List.of("keep", "delete")))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "batch")
			.addEdge("batch", StateGraph.END);

		RunnableConfig runB = RunnableConfig.builder().threadId("delta-sentinel-b").build();
		OverAllState finalStateB = seqTerminalRemovalGraph.compile(compileConfig).invoke(Map.of(), runB).orElseThrow();
		assertThat(finalStateB.value("custom")).isEmpty();
		assertThat(seqTerminalRemovalGraph.compile(compileConfig).getState(runB).state().value("custom")).isEmpty();
		Checkpoint checkpointB = saver.get(runB).orElseThrow();
		assertThat(checkpointB.getState()).doesNotContainKey("custom");
		assertThat(checkpointB.externalValues()).doesNotContainKey("custom");

		// (c) Single update returning MARK_FOR_REMOVAL removes key and checkpoint entry
		StateGraph singleRemovalGraph = new StateGraph(() -> Map.of("custom", reducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("custom", "seed")))
			.addNode("remove", (s, c) -> CompletableFuture.completedFuture(Map.of("custom", "delete")))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "remove")
			.addEdge("remove", StateGraph.END);

		RunnableConfig runC = RunnableConfig.builder().threadId("delta-sentinel-c").build();
		OverAllState finalStateC = singleRemovalGraph.compile(compileConfig).invoke(Map.of(), runC).orElseThrow();
		assertThat(finalStateC.value("custom")).isEmpty();
		assertThat(singleRemovalGraph.compile(compileConfig).getState(runC).state().value("custom")).isEmpty();
		Checkpoint checkpointC = saver.get(runC).orElseThrow();
		assertThat(checkpointC.getState()).doesNotContainKey("custom");
		assertThat(checkpointC.externalValues()).doesNotContainKey("custom");
	}

	@Test
	@DisplayName("34. AppendStrategy(false) should skip rejected tail duplicates when assigning emission order")
	void testAppendStrategyDistinctSkipsRejectedTailDuplicatesForEmissionOrder() throws Exception {
		UserMessage seed = new UserMessage("seed");
		AssistantMessage msgA = new AssistantMessage("dup-a");
		AssistantMessage msgA2 = new AssistantMessage("dup-a");
		AssistantMessage msgB = new AssistantMessage("tail-b");
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) Same-reference duplicate at tail of step: [msgA, msgB, msgA] -> committed [seed, msgA, msgB], emit msgB
		StateGraph sameRefDupGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, msgB, msgA))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var sameRefOutputs = sameRefDupGraph.compile()
			.stream(Map.of("messages", List.of(seed)), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> sameRefOutput = sameRefOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(sameRefOutput.state().value("messages")).contains(List.of(seed, msgA, msgB));
		assertThat(sameRefOutput.message()).isEqualTo(msgB);

		// (b) Value-equal distinct reference duplicate at tail: [msgA, msgB, msgA2] -> committed [seed, msgA, msgB], emit msgB
		StateGraph equalDupGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, msgB, msgA2))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var equalDupOutputs = equalDupGraph.compile()
			.stream(Map.of("messages", List.of(seed)), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> equalDupOutput = equalDupOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(equalDupOutput.state().value("messages")).contains(List.of(seed, msgA, msgB));
		assertThat(equalDupOutput.message()).isEqualTo(msgB);

		// (c) after.equals(before) path with removals + rejected tail duplicate
		AssistantMessage oldA = new AssistantMessage("dup-a");
		AssistantMessage oldB = new AssistantMessage("tail-b");
		StateGraph afterEqualsBeforeDupGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages",
							SequentialUpdates.of(List.of(List.of(new RemoveByValue<>(oldA), new RemoveByValue<>(oldB),
									msgA, msgB, msgA2))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var afterEqualsOutputs = afterEqualsBeforeDupGraph.compile()
			.stream(Map.of("messages", List.of(oldA, oldB)), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> afterEqualsOutput = afterEqualsOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(afterEqualsOutput.state().value("messages")).contains(List.of(msgA, msgB));
		assertThat(afterEqualsOutput.message()).isEqualTo(msgB);
	}

	@Test
	@DisplayName("35. AppendStrategy(false) should not refresh rejected candidates on no-op or non-message removals")
	void testAppendStrategyDistinctDoesNotRefreshRejectedCandidatesOnNoOpRemovals() throws Exception {
		AssistantMessage msgA = new AssistantMessage("same-a");
		AssistantMessage msgC = new AssistantMessage("new-c");
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) No-op custom RemoveIdentifier + same Message A -> A is kept from history, rejected from step, emit null
		AtomicInteger noOpCalls = new AtomicInteger();
		AppenderChannel.RemoveIdentifier<Object> noOpRemove = (element, atIndex) -> {
			noOpCalls.incrementAndGet();
			return 1;
		};
		StateGraph noOpGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, noOpRemove))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var noOpOutputs = noOpGraph.compile()
			.stream(Map.of("messages", List.of(msgA)), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> noOpOutput = noOpOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(noOpCalls).hasValue(1);
		assertThat(noOpOutput.state().value("messages")).contains(List.of(msgA));
		assertThat(noOpOutput.message()).isNull();

		// (b) Custom RemoveIdentifier removing only non-message "marker" -> no Message removal provenance, emit null
		AppenderChannel.RemoveIdentifier<Object> removeMarker = (element, atIndex) -> "marker".equals(element) ? 0 : 1;
		StateGraph nonMsgRemoveGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, removeMarker))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var nonMsgOutputs = nonMsgRemoveGraph.compile()
			.stream(Map.of("messages", List.of("marker", msgA)), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> nonMsgOutput = nonMsgOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(nonMsgOutput.state().value("messages")).contains(List.of(msgA));
		assertThat(nonMsgOutput.message()).isNull();

		// (c) One-shot RemoveIdentifier matching msgA removes and reappends msgA in a single call -> emit msgA
		AtomicInteger oneShotCalls = new AtomicInteger();
		AppenderChannel.RemoveIdentifier<Object> oneShotRemoveA = (element, atIndex) -> {
			if (oneShotCalls.getAndIncrement() > 0) {
				throw new IllegalStateException("One-shot RemoveIdentifier invoked more than once");
			}
			return msgA.equals(element) ? 0 : 1;
		};
		StateGraph matchingRemoveGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, oneShotRemoveA))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var matchingOutputs = matchingRemoveGraph.compile()
			.stream(Map.of("messages", List.of(msgA)), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> matchingOutput = matchingOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(oneShotCalls).hasValue(1);
		assertThat(matchingOutput.state().value("messages")).contains(List.of(msgA));
		assertThat(matchingOutput.message()).isEqualTo(msgA);

		// (d) Multi-step batch: [msgC], [msgA, noOpRemove] -> msgC remains latest emitted, not stale msgA
		StateGraph twoStepNoOpGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", SequentialUpdates.of(
					List.of(List.of(msgC), List.of(msgA, (AppenderChannel.RemoveIdentifier<Object>) (el, idx) -> 1))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var twoStepNoOpOutputs = twoStepNoOpGraph.compile()
			.stream(Map.of("messages", List.of(msgA)), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> twoStepNoOpOutput = twoStepNoOpOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(twoStepNoOpOutput.state().value("messages")).contains(List.of(msgA, msgC));
		assertThat(twoStepNoOpOutput.message()).isEqualTo(msgC);

		// (e) Duplicate history [msgA, msgA] deduplicated to [msgA] on no-op removal step -> no emission (null)
		StateGraph dupHistoryNoOpGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages", SequentialUpdates
						.of(List.of(List.of(msgA, (AppenderChannel.RemoveIdentifier<Object>) (el, idx) -> 1))))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var dupHistoryNoOpOutputs = dupHistoryNoOpGraph.compile()
			.stream(Map.of("messages", List.of(msgA, msgA)), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> dupHistoryNoOpOutput = dupHistoryNoOpOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(dupHistoryNoOpOutput.state().value("messages")).contains(List.of(msgA));
		assertThat(dupHistoryNoOpOutput.message()).isNull();
	}

	@Test
	@DisplayName("36. AppendStrategy(false) should preserve older surviving duplicate on later distinct collapse")
	@SuppressWarnings("unchecked")
	void testAppendStrategyDistinctPreservesOldDuplicateOnLaterDistinctCollapse() throws Exception {
		AssistantMessage oldA = new AssistantMessage("dup-a");
		AssistantMessage a2 = new AssistantMessage("dup-a");
		AssistantMessage msgB = new AssistantMessage("mid-b");
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) Single-item step appends a2, [msgB] triggers distinct() keeping oldA, RemoveByValue(msgB) leaves [oldA]
		AtomicReference<List<Message>> liveAfterA = new AtomicReference<>();
		StateGraph distinctCollapseGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages",
							SequentialUpdates.of(List.of(a2, List.of(msgB), RemoveByValue.of(msgB))))))
			.addNode("verify", (s, c) -> {
				liveAfterA.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var distinctCollapseOutputs = distinctCollapseGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> distinctCollapseOutput = distinctCollapseOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterA.get()).hasSize(1);
		assertThat(liveAfterA.get().get(0)).isSameAs(oldA);
		assertThat(distinctCollapseOutput.state().value("messages")).contains(List.of(oldA));
		assertThat(distinctCollapseOutput.message()).isNull();

		// (b) Same-reference variant: [oldA] + SequentialUpdates(oldA, [msgB], RemoveByValue(msgB)) -> emit null
		AtomicReference<List<Message>> liveAfterB = new AtomicReference<>();
		StateGraph sameRefCollapseGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages",
							SequentialUpdates.of(List.of(oldA, List.of(msgB), RemoveByValue.of(msgB))))))
			.addNode("verify", (s, c) -> {
				liveAfterB.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var sameRefCollapseOutputs = sameRefCollapseGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> sameRefCollapseOutput = sameRefCollapseOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterB.get()).hasSize(1);
		assertThat(liveAfterB.get().get(0)).isSameAs(oldA);
		assertThat(sameRefCollapseOutput.state().value("messages")).contains(List.of(oldA));
		assertThat(sameRefCollapseOutput.message()).isNull();

		// (c) Explicit removal of oldA makes a2 the surviving duplicate -> emit a2
		AtomicReference<List<Message>> liveAfterC = new AtomicReference<>();
		StateGraph explicitRemovalGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages",
							SequentialUpdates
								.of(List.of(a2, List.of(RemoveByValue.of(oldA), msgB), RemoveByValue.of(msgB))))))
			.addNode("verify", (s, c) -> {
				liveAfterC.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var explicitRemovalOutputs = explicitRemovalGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> explicitRemovalOutput = explicitRemovalOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterC.get()).hasSize(1);
		assertThat(liveAfterC.get().get(0)).isSameAs(a2);
		assertThat(explicitRemovalOutput.state().value("messages")).contains(List.of(a2));
		assertThat(explicitRemovalOutput.message()).isSameAs(a2);

		// (d) Same-reference explicit removal: oldA removed & newly appended oldA survives -> emit oldA
		AtomicReference<List<Message>> liveAfterD = new AtomicReference<>();
		StateGraph sameRefExplicitRemovalGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages",
							SequentialUpdates
								.of(List.of(oldA, List.of(RemoveByValue.of(oldA), msgB), RemoveByValue.of(msgB))))))
			.addNode("verify", (s, c) -> {
				liveAfterD.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var sameRefExplicitRemovalOutputs = sameRefExplicitRemovalGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> sameRefExplicitRemovalOutput = sameRefExplicitRemovalOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterD.get()).hasSize(1);
		assertThat(liveAfterD.get().get(0)).isSameAs(oldA);
		assertThat(sameRefExplicitRemovalOutput.state().value("messages")).contains(List.of(oldA));
		assertThat(sameRefExplicitRemovalOutput.message()).isSameAs(oldA);
	}

	@Test
	@DisplayName("37. Empty SequentialUpdates should preserve existing REPLACE and APPEND state")
	void testEmptySequentialUpdatesPreservesExistingReplaceState() throws Exception {
		SequentialUpdates emptySeq = SequentialUpdates.of(List.of());

		// (a) Static OverAllState.updateState preserves both REPLACE and APPEND keys
		Map<String, KeyStrategy> strategies = Map.of("k", KeyStrategy.REPLACE, "items", KeyStrategy.APPEND);
		Map<String, Object> staticUpdated = OverAllState.updateState(Map.of("k", "existing", "items", List.of("a")),
				Map.of("k", emptySeq, "items", emptySeq), strategies);
		assertThat(staticUpdated).containsEntry("k", "existing").containsEntry("items", List.of("a"));

		// (b) CompiledGraph.updateState preserves REPLACE key on both plain MemorySaver and externalized MemorySaver
		StateGraph plainGraph = new StateGraph(() -> Map.of("k", new ReplaceStrategy()))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("k", "existing")))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", StateGraph.END);

		MemorySaver plainSaver = MemorySaver.builder().managedCheckpoints(false).build();
		CompiledGraph plainCompiled = plainGraph
			.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(plainSaver).build()).build());
		RunnableConfig plainConfig = RunnableConfig.builder().threadId("empty-seq-plain").build();
		plainCompiled.invoke(Map.of(), plainConfig);
		RunnableConfig updatedPlainConfig = plainCompiled.updateState(plainConfig, Map.of("k", emptySeq));
		assertThat(plainCompiled.getState(updatedPlainConfig).state().value("k")).contains("existing");

		MemorySaver managedSaver = MemorySaver.builder().managedCheckpoints(true).build();
		LocalCheckpointBlobStore blobStore = managedSaver.checkpointBlobStore("empty-seq-managed");
		CompiledGraph managedCompiled = plainGraph.compile(CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(managedSaver).build())
			.checkpointBlobStore(blobStore)
			.externalizeCheckpointKeys("k")
			.build());
		RunnableConfig managedConfig = RunnableConfig.builder().threadId("empty-seq-managed").build();
		managedCompiled.invoke(Map.of(), managedConfig);
		RunnableConfig updatedManagedConfig = managedCompiled.updateState(managedConfig, Map.of("k", emptySeq));
		assertThat(managedCompiled.getState(updatedManagedConfig).state().value("k")).contains("existing");

		// (c) Instance OverAllState.updateState preserves REPLACE key
		OverAllState instanceState = new OverAllState();
		instanceState.registerKeyAndStrategy("k", KeyStrategy.REPLACE);
		instanceState.updateState(Map.of("k", "existing"));
		instanceState.updateState(Map.of("k", emptySeq));
		assertThat(instanceState.value("k")).contains("existing");
	}

	@Test
	@DisplayName("38. AppendStrategy(false) collapse after scalar duplicate should not revive rejected candidate")
	@SuppressWarnings("unchecked")
	void testAppendStrategyDistinctCollapseDoesNotReviveRejectedDuplicate() throws Exception {
		AssistantMessage oldA = new AssistantMessage("dup-a");
		AssistantMessage a2 = new AssistantMessage("dup-a");
		AssistantMessage a3 = new AssistantMessage("dup-a");
		AssistantMessage msgB = new AssistantMessage("new-b");
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) [oldA] -> SequentialUpdates([msgB], a2, [a3]) commits [oldA, msgB] and emits msgB
		AtomicReference<List<Message>> liveAfterA = new AtomicReference<>();
		StateGraph scalarThenDistinctGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB), a2, List.of(a3))))))
			.addNode("verify", (s, c) -> {
				liveAfterA.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var scalarThenDistinctOutputs = scalarThenDistinctGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> scalarThenDistinctOutput = scalarThenDistinctOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterA.get()).hasSize(2);
		assertThat(liveAfterA.get().get(0)).isSameAs(oldA);
		assertThat(liveAfterA.get().get(1)).isSameAs(msgB);
		assertThat(scalarThenDistinctOutput.state().value("messages")).contains(List.of(oldA, msgB));
		assertThat(scalarThenDistinctOutput.message()).isSameAs(msgB);

		// (b) Same-reference variant: [oldA] -> SequentialUpdates([msgB], oldA, [oldA]) commits [oldA, msgB] and emits msgB
		StateGraph sameRefScalarCollapseGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB), oldA, List.of(oldA))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var sameRefOutputs = sameRefScalarCollapseGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> sameRefOutput = sameRefOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(sameRefOutput.state().value("messages")).contains(List.of(oldA, msgB));
		assertThat(sameRefOutput.message()).isSameAs(msgB);

		// (c) Explicit full removal of [oldA, a2] followed by [a3] promotes a3 -> emit a3
		AtomicReference<List<Message>> liveAfterC = new AtomicReference<>();
		StateGraph fullReplaceGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages",
							SequentialUpdates
								.of(List.of(List.of(msgB), a2, List.of(RemoveByValue.of(oldA), RemoveByValue.of(a2), a3))))))
			.addNode("verify", (s, c) -> {
				liveAfterC.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var fullReplaceOutputs = fullReplaceGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> fullReplaceOutput = fullReplaceOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterC.get()).hasSize(2);
		assertThat(liveAfterC.get().get(0)).isSameAs(msgB);
		assertThat(liveAfterC.get().get(1)).isSameAs(a3);
		assertThat(fullReplaceOutput.state().value("messages")).contains(List.of(msgB, a3));
		assertThat(fullReplaceOutput.message()).isSameAs(a3);
	}

	@Test
	@DisplayName("39. SNAPSHOTS mode without checkpoint saver should track sequential messages cleanly")
	void testSnapshotsModeWithoutCheckpointSaverStillTracksSequentialMessages() throws Exception {
		CompileConfig noSaverConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().build())
			.build();
		RunnableConfig snapshotsConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.SNAPSHOTS)
			.build();

		// (a) Custom messages reducer emitting a message on "emit" is tracked before checkpointless fallthrough
		KeyStrategy emittingCustomReducer = (oldVal, newVal) -> {
			List<Object> base = new ArrayList<>(oldVal instanceof List<?> list ? list : List.of());
			if ("emit".equals(newVal)) {
				base.add(new UserMessage("emitted-" + (base.size() + 1)));
			}
			return base;
		};
		StateGraph customSnapshotGraph = new StateGraph(() -> Map.of("messages", emittingCustomReducer))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of("noop", "emit")))))
			.addEdge(StateGraph.START, "step")
			.addEdge("step", StateGraph.END);
		var customSnapshotOutputs = customSnapshotGraph.compile(noSaverConfig)
			.stream(Map.of(), snapshotsConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> customStepOut = customSnapshotOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(customStepOut.message()).isNotNull();
		assertThat(customStepOut.message().getText()).isEqualTo("emitted-1");

		// (b) Built-in AppendStrategy(false) does not fall back to null history and revive rejected duplicate
		AssistantMessage oldA = new AssistantMessage("existing-a");
		StateGraph distinctSnapshotGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(oldA), List.of())))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var distinctSnapshotOutputs = distinctSnapshotGraph.compile(noSaverConfig)
			.stream(Map.of(), snapshotsConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> distinctStepOut = distinctSnapshotOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(distinctStepOut.message()).isNull();

		// (c) With managed MemorySaver in SNAPSHOTS mode, output is StateSnapshot and delta codec is preserved
		MemorySaver saver = MemorySaver.builder().managedCheckpoints(true).build();
		LocalCheckpointBlobStore blobStore = saver.checkpointBlobStore("snapshots-delta-msg");
		CompileConfig managedSnapshotConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.checkpointBlobStore(blobStore)
			.externalizeCheckpointKeys("messages")
			.checkpointDeltaKeys("messages")
			.build();
		AssistantMessage deltaMsg = new AssistantMessage("snapshot-delta");
		StateGraph managedDeltaGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy()))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldA))))
			.addNode("batch",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(deltaMsg))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "batch")
			.addEdge("batch", StateGraph.END);
		RunnableConfig managedSnapshotsRun = RunnableConfig.builder()
			.threadId("snapshots-delta-thread")
			.streamMode(CompiledGraph.StreamMode.SNAPSHOTS)
			.build();
		var managedOutputs = managedDeltaGraph.compile(managedSnapshotConfig)
			.stream(Map.of(), managedSnapshotsRun)
			.collectList()
			.block(Duration.ofSeconds(5));
		var batchOutput = managedOutputs.stream()
			.filter(o -> "batch".equals(o.node()))
			.findFirst()
			.orElseThrow();
		assertThat(batchOutput).isInstanceOf(StateSnapshot.class);
		assertThat(saver.get(managedSnapshotsRun).orElseThrow().externalValues().get("messages").get("codec"))
			.startsWith("reducer-delta-v1:");
	}

	@Test
	@DisplayName("40. ReplaceAllWith generating new messages equal to prior history should still attribute emission")
	void testReplaceAllWithGeneratedMessageEqualToPriorHistoryIsAttributed() throws Exception {
		UserMessage oldX = new UserMessage("same-summary");
		UserMessage oldY = new UserMessage("other-entry");
		UserMessage trigger = new UserMessage("summarize");
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) [oldX] -> ReplaceAllWith([trigger]) synthesizes newX value-equal to oldX -> emit newX
		UserMessage newXA = new UserMessage(oldX.getText());
		KeyStrategy equalHistorySynthReducer = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?>) {
				return new ArrayList<>(List.of(newXA));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph equalSynthGraph = new StateGraph(() -> Map.of("messages", equalHistorySynthReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(trigger)))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var equalSynthOutputs = equalSynthGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> equalSynthOut = equalSynthOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(equalSynthOut.message()).isSameAs(newXA);

		// (b) Strict-subset synthesized reset: [oldX, oldY] -> [newXB] -> emit newXB
		UserMessage newXB = new UserMessage(oldX.getText());
		KeyStrategy subsetSynthReducer = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?>) {
				return new ArrayList<>(List.of(newXB));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph subsetSynthGraph = new StateGraph(() -> Map.of("messages", subsetSynthReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX, oldY))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(trigger)))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var subsetSynthOutputs = subsetSynthGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> subsetSynthOut = subsetSynthOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(subsetSynthOut.message()).isSameAs(newXB);

		// (c) Partial reset: [oldX, oldY] -> [newXC, oldY] -> emit newXC (oldY reference stayed untouched)
		UserMessage newXC = new UserMessage(oldX.getText());
		KeyStrategy partialSynthReducer = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?>) {
				return new ArrayList<>(List.of(newXC, oldY));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph partialSynthGraph = new StateGraph(() -> Map.of("messages", partialSynthReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX, oldY))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(trigger)))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var partialSynthOutputs = partialSynthGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> partialSynthOut = partialSynthOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(partialSynthOut.message()).isSameAs(newXC);

		// (d) Pure truncation keeping oldX reference: [oldX, oldY] -> [oldX] -> emit null
		KeyStrategy truncateToFirstReducer = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?> && oldVal instanceof List<?> list && !list.isEmpty()) {
				return new ArrayList<>(List.of(list.get(0)));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph truncateGraph = new StateGraph(() -> Map.of("messages", truncateToFirstReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX, oldY))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(trigger)))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var truncateOutputs = truncateGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> truncateOut = truncateOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(truncateOut.message()).isNull();
	}

	@Test
	@DisplayName("41. Non-reset custom reducer generating value-equal residuals should attribute new references")
	@SuppressWarnings("unchecked")
	void testNonResetGeneratedValueEqualResidualsAreAttributed() throws Exception {
		UserMessage oldX = new UserMessage("history-x");
		UserMessage oldY = new UserMessage("history-y");
		AssistantMessage msgA = new AssistantMessage("candidate-a");
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) [oldX] + [msgA] -> [msgA, newXA] where newXA != oldX && newXA.equals(oldX) -> emit newXA
		UserMessage newXA = new UserMessage(oldX.getText());
		KeyStrategy tailResidualReducer = (oldVal, newVal) -> {
			if (newVal instanceof List<?> items && items.equals(List.of(msgA))) {
				return new ArrayList<>(List.of(msgA, newXA));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		AtomicReference<List<Message>> liveAfterA = new AtomicReference<>();
		StateGraph tailResidualGraph = new StateGraph(() -> Map.of("messages", tailResidualReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA))))))
			.addNode("verify", (s, c) -> {
				liveAfterA.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var tailResidualOutputs = tailResidualGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> tailResidualOut = tailResidualOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterA.get()).hasSize(2);
		assertThat(liveAfterA.get().get(0)).isSameAs(msgA);
		assertThat(liveAfterA.get().get(1)).isSameAs(newXA);
		assertThat(tailResidualOut.message()).isSameAs(newXA);

		// (b) Reverse order [newXB, msgA] then RemoveByValue(msgA) -> leaves [newXB] and emits newXB
		UserMessage newXB = new UserMessage(oldX.getText());
		KeyStrategy headResidualReducer = (oldVal, newVal) -> {
			if (newVal instanceof List<?> items && items.equals(List.of(msgA))) {
				return new ArrayList<>(List.of(newXB, msgA));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph headResidualGraph = new StateGraph(() -> Map.of("messages", headResidualReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA), RemoveByValue.of(msgA))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var headResidualOutputs = headResidualGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> headResidualOut = headResidualOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(headResidualOut.message()).isSameAs(newXB);

		// (c) Non-reset equal-history generated replacement: [oldX] + "refresh" -> [newXC] -> emit newXC
		UserMessage newXC = new UserMessage(oldX.getText());
		KeyStrategy refreshEqualReducer = (oldVal, newVal) -> {
			if ("refresh".equals(newVal)) {
				return new ArrayList<>(List.of(newXC));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph refreshEqualGraph = new StateGraph(() -> Map.of("messages", refreshEqualReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of("refresh")))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var refreshEqualOutputs = refreshEqualGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> refreshEqualOut = refreshEqualOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(refreshEqualOut.message()).isSameAs(newXC);

		// (d) Untouched sibling oldY stays at order 0 while newXD is attributed
		UserMessage newXD = new UserMessage(oldX.getText());
		KeyStrategy siblingPreserveReducer = (oldVal, newVal) -> {
			if (newVal instanceof List<?> items && items.equals(List.of(msgA, oldY))) {
				return new ArrayList<>(List.of(oldY, msgA, newXD));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph siblingEmitGraph = new StateGraph(() -> Map.of("messages", siblingPreserveReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX, oldY))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, oldY))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var siblingEmitOutputs = siblingEmitGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> siblingEmitOut = siblingEmitOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(siblingEmitOut.message()).isSameAs(newXD);

		StateGraph siblingRemoveBothGraph = new StateGraph(() -> Map.of("messages", siblingPreserveReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldX, oldY))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages", SequentialUpdates
						.of(List.of(List.of(msgA, oldY), List.of(RemoveByValue.of(msgA), RemoveByValue.of(newXD)))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var siblingRemoveBothOutputs = siblingRemoveBothGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> siblingRemoveBothOut = siblingRemoveBothOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(siblingRemoveBothOut.state().value("messages")).contains(List.of(oldY));
		assertThat(siblingRemoveBothOut.message()).isNull();
	}

	@Test
	@DisplayName("42. Indexed removal in sequential batch should refresh observed duplicate identity")
	@SuppressWarnings("unchecked")
	void testIndexedRemovalRefreshesObservedDuplicateIdentity() throws Exception {
		UserMessage msgA1 = new UserMessage("duplicate-text");
		UserMessage msgA2 = new UserMessage("duplicate-text");
		UserMessage msgB = new UserMessage("other-text");
		assertThat(msgA2).isEqualTo(msgA1);
		assertThat(msgA2).isNotSameAs(msgA1);

		AppenderChannel.RemoveIdentifier<Object> removeIndex0 = (el, idx) -> idx == 0 ? 0 : 1;
		AppenderChannel.RemoveIdentifier<Object> removeIndex1 = (el, idx) -> idx == 1 ? 0 : 1;
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) [A1, A2] -> [A2, removeIndex(1)] then removeIndex(0) -> A2 survives and is emitted
		AtomicReference<List<Message>> liveAfterA = new AtomicReference<>();
		StateGraph graphA = new StateGraph(() -> Map.of("messages", new AppendStrategy(true)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA1, msgA2))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA2, removeIndex1), removeIndex0)))))
			.addNode("verify", (s, c) -> {
				liveAfterA.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsA = graphA.compile().stream(Map.of(), valuesConfig).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> outA = outputsA.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterA.get()).hasSize(1);
		assertThat(liveAfterA.get().get(0)).isSameAs(msgA2);
		assertThat(outA.message()).isSameAs(msgA2);

		// (b) [A1, A2] -> [A2, removeIndex(1)] then removeIndex(1) -> only pre-batch A1 remains -> null
		AtomicReference<List<Message>> liveAfterB = new AtomicReference<>();
		StateGraph graphB = new StateGraph(() -> Map.of("messages", new AppendStrategy(true)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA1, msgA2))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA2, removeIndex1), removeIndex1)))))
			.addNode("verify", (s, c) -> {
				liveAfterB.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsB = graphB.compile().stream(Map.of(), valuesConfig).collectList().block(Duration.ofSeconds(5));
		StreamingOutput<?> outB = outputsB.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterB.get()).hasSize(1);
		assertThat(liveAfterB.get().get(0)).isSameAs(msgA1);
		assertThat(outB.message()).isNull();

		// (c) Same-reference duplicates [A, A]: removing index 1 emits null; removing index 0 emits A
		StateGraph sameRefDropNewGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(true)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA1))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA1), removeIndex1)))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var sameRefDropNewOutputs = sameRefDropNewGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> sameRefDropNewOut = sameRefDropNewOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(sameRefDropNewOut.message()).isNull();

		StateGraph sameRefDropOldGraph = new StateGraph(() -> Map.of("messages", new AppendStrategy(true)))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA1))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA1), removeIndex0)))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var sameRefDropOldOutputs = sameRefDropOldGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> sameRefDropOldOut = sameRefDropOldOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(sameRefDropOldOut.message()).isSameAs(msgA1);

		// (d) Custom non-built-in reducer reordering [A1, A2, B] -> [A1, B, A2] then dropping A1 emits A2
		KeyStrategy customReorderReducer = (oldVal, newVal) -> {
			if (newVal instanceof List<?> items && items.equals(List.of(msgA2))) {
				return new ArrayList<>(List.of(msgA1, msgB, msgA2));
			}
			if ("drop-first".equals(newVal)) {
				return new ArrayList<>(List.of(msgB, msgA2));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph customGraph = new StateGraph(() -> Map.of("messages", customReorderReducer))
			.addNode("seed",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA1, msgA2, msgB))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA2), "drop-first")))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var customOutputs = customGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> customOut = customOutputs.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(customOut.message()).isSameAs(msgA2);
	}

	@Test
	@DisplayName("43. Delegating append reducers should observe custom RemoveIdentifier and preserve RemoveByValue type")
	@SuppressWarnings("unchecked")
	void testDelegatingAppendReducerObservesCustomRemoveIdentifier() throws Exception {
		UserMessage msgA = new UserMessage("message-a");
		UserMessage msgB = new UserMessage("message-b");
		UserMessage dupA1 = new UserMessage("dup-text");
		UserMessage dupA2 = new UserMessage("dup-text");
		assertThat(dupA2).isEqualTo(dupA1);
		assertThat(dupA2).isNotSameAs(dupA1);

		AppenderChannel.RemoveIdentifier<Object> removeIndex0 = (el, idx) -> idx == 0 ? 0 : 1;
		AppenderChannel.RemoveIdentifier<Object> removeIndex1 = (el, idx) -> idx == 1 ? 0 : 1;
		AppenderChannel.RemoveIdentifier<Object> noOpRemove = (el, idx) -> 1;
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		KeyStrategy metricsAppendWrapper = (oldVal, newVal) -> KeyStrategy.APPEND.apply(oldVal, newVal);

		// (a) [msgA, msgB] -> delegating KeyStrategy.APPEND with [msgB, removeIndex(1)] -> emits msgB
		AtomicReference<List<Message>> liveAfterA = new AtomicReference<>();
		StateGraph delegatingGraphA = new StateGraph(() -> Map.of("messages", metricsAppendWrapper))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA, msgB))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB, removeIndex1))))))
			.addNode("verify", (s, c) -> {
				liveAfterA.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsA = delegatingGraphA.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outA = outputsA.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterA.get()).hasSize(2);
		assertThat(liveAfterA.get().get(0)).isSameAs(msgA);
		assertThat(liveAfterA.get().get(1)).isSameAs(msgB);
		assertThat(outA.message()).isSameAs(msgB);

		// (b) Delegating KeyStrategy.APPEND with equal duplicates [dupA1, dupA2] -> [dupA2, removeIndex(1)] then removeIndex(0) -> emits dupA2
		AtomicReference<List<Message>> liveAfterB = new AtomicReference<>();
		StateGraph delegatingGraphB = new StateGraph(() -> Map.of("messages", metricsAppendWrapper))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(dupA1, dupA2))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(dupA2, removeIndex1), removeIndex0)))))
			.addNode("verify", (s, c) -> {
				liveAfterB.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsB = delegatingGraphB.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outB = outputsB.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterB.get()).hasSize(1);
		assertThat(liveAfterB.get().get(0)).isSameAs(dupA2);
		assertThat(outB.message()).isSameAs(dupA2);

		// (c) Delegating AppendStrategy(false) with no-op custom RemoveIdentifier -> does not emit msgB
		KeyStrategy metricsDistinctWrapper = (oldVal, newVal) -> new AppendStrategy(false).apply(oldVal, newVal);
		StateGraph delegatingDistinctGraph = new StateGraph(() -> Map.of("messages", metricsDistinctWrapper))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA, msgB))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB, noOpRemove))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var outputsC = delegatingDistinctGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outC = outputsC.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(outC.message()).isNull();

		// (d) Custom reducer inspecting instanceof RemoveByValue directly keeps RemoveByValue unwrapped and refreshes msgA
		KeyStrategy customRemoveByValueReducer = (oldVal, newVal) -> {
			List<Object> result = new ArrayList<>(oldVal instanceof List<?> list ? list : List.of());
			if (newVal instanceof List<?> items) {
				for (Object item : items) {
					if (item instanceof RemoveByValue<?> rbv) {
						result.remove(rbv.value());
					}
					else {
						result.add(item);
					}
				}
				return result;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph customRemoveByValueGraph = new StateGraph(() -> Map.of("messages", customRemoveByValueReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA, msgB))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(RemoveByValue.of(msgA), msgA))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var outputsD = customRemoveByValueGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outD = outputsD.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(outD.state().value("messages")).contains(List.of(msgB, msgA));
		assertThat(outD.message()).isSameAs(msgA);
	}

	@Test
	@DisplayName("44. Custom removal directives preserve identity/concrete type and in-place mutations are detected")
	@SuppressWarnings("unchecked")
	void testCustomRemoveDirectiveIdentityPreservedAndInPlaceMutationDetected() throws Exception {
		UserMessage msgA = new UserMessage("message-a");
		UserMessage newA = new UserMessage("message-a");
		UserMessage newA2 = new UserMessage("message-a");
		UserMessage msgB = new UserMessage("message-b");
		assertThat(newA).isEqualTo(msgA).isNotSameAs(msgA);
		assertThat(newA2).isEqualTo(msgA).isNotSameAs(msgA);

		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		final class TaggedRemoveDirective implements AppenderChannel.RemoveIdentifier<Object> {

			private final String tag;

			private TaggedRemoveDirective(String tag) {
				this.tag = tag;
			}

			@Override
			public int compareTo(Object element, int atIndex) {
				throw new IllegalStateException("Unexpected compareTo invocation for " + this.tag);
			}

		}

		// (a1) Custom RemoveIdentifier preserves exact concrete class & reference when passed to custom reducer
		TaggedRemoveDirective directive = new TaggedRemoveDirective("remove-first-a");
		AtomicReference<Object> seenDirective = new AtomicReference<>();
		KeyStrategy concreteClassDispatchReducer = (oldVal, newVal) -> {
			List<Object> list = new ArrayList<>(oldVal instanceof List<?> cur ? cur : List.of());
			if (newVal instanceof List<?> items) {
				for (Object item : items) {
					if (item instanceof TaggedRemoveDirective tagged && item == directive) {
						seenDirective.set(tagged);
						list.remove(msgA);
					}
					else {
						list.add(item);
					}
				}
				return list;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph directiveDispatchGraph = new StateGraph(() -> Map.of("messages", concreteClassDispatchReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA, msgB))))
			.addNode("step",
					(s, c) -> CompletableFuture
						.completedFuture(Map.of("messages", SequentialUpdates.of(List.of(List.of(directive, msgA))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var outputsA1 = directiveDispatchGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outA1 = outputsA1.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(seenDirective.get()).isSameAs(directive);
		assertThat(outA1.message()).isSameAs(msgA);

		// (a2) Retaining the custom RemoveIdentifier in committed state keeps the exact directive instance
		TaggedRemoveDirective retainedDirective = new TaggedRemoveDirective("retain-me");
		AtomicReference<List<Object>> liveWithRetainedDirective = new AtomicReference<>();
		KeyStrategy retainingReducer = (oldVal, newVal) -> {
			List<Object> list = new ArrayList<>(oldVal instanceof List<?> cur ? cur : List.of());
			if (newVal instanceof AppenderChannel.RemoveIdentifier<?>) {
				list.add(newVal);
				return list;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph retainDirectiveGraph = new StateGraph(() -> Map.of("messages", retainingReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA))))
			.addNode("step",
					(s, c) -> CompletableFuture
						.completedFuture(Map.of("messages", SequentialUpdates.of(List.of(retainedDirective)))))
			.addNode("verify", (s, c) -> {
				liveWithRetainedDirective.set((List<Object>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		retainDirectiveGraph.compile().stream(Map.of(), valuesConfig).collectList().block(Duration.ofSeconds(5));
		assertThat(liveWithRetainedDirective.get()).hasSize(2);
		assertThat(liveWithRetainedDirective.get().get(1)).isSameAs(retainedDirective);

		// (b) Custom reducer mutating current list in place ([oldA] -> [newA], returning same list reference)
		AtomicReference<List<Object>> liveInPlace = new AtomicReference<>();
		KeyStrategy inPlaceMutatingReducer = (oldVal, newVal) -> {
			if ("mutate-in-place".equals(newVal) && oldVal instanceof List<?> cur) {
				((List<Object>) cur).set(0, newA);
				return cur;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph inPlaceGraph = new StateGraph(() -> Map.of("messages", inPlaceMutatingReducer))
			.addNode("seed",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages", new ArrayList<>(List.of(msgA)))))
			.addNode("step",
					(s, c) -> CompletableFuture
						.completedFuture(Map.of("messages", SequentialUpdates.of(List.of("mutate-in-place")))))
			.addNode("verify", (s, c) -> {
				liveInPlace.set((List<Object>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsB = inPlaceGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outB = outputsB.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveInPlace.get()).hasSize(1);
		assertThat(liveInPlace.get().get(0)).isSameAs(newA);
		assertThat(outB.message()).isSameAs(newA);

		// (c) ReplaceAllWith handled by a custom reducer mutating the current list in place
		KeyStrategy inPlaceReplaceAllReducer = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?> && oldVal instanceof List<?> cur) {
				((List<Object>) cur).set(0, newA2);
				return cur;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph inPlaceReplaceGraph = new StateGraph(() -> Map.of("messages", inPlaceReplaceAllReducer))
			.addNode("seed",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages", new ArrayList<>(List.of(msgA)))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(msgA)))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var outputsC = inPlaceReplaceGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outC = outputsC.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(outC.message()).isSameAs(newA2);

		// (d) Delegating MessageIdStrategy wrapper refreshes same-reference replacement by messageId
		UserMessage msgId1 = UserMessage.builder()
			.text("id-1")
			.metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "id-1"))
			.build();
		UserMessage msgId2 = UserMessage.builder()
			.text("id-2")
			.metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "id-2"))
			.build();
		KeyStrategy delegatingMessageIdWrapper = (oldVal, newVal) -> new MessageIdStrategy().apply(oldVal, newVal);
		StateGraph delegatingMessageIdGraph = new StateGraph(() -> Map.of("messages", delegatingMessageIdWrapper))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgId1, msgId2))))
			.addNode("step",
					(s, c) -> CompletableFuture
						.completedFuture(Map.of("messages", SequentialUpdates.of(List.of(List.of(msgId1))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var outputsD = delegatingMessageIdGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outD = outputsD.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(outD.message()).isSameAs(msgId1);
	}

	@Test
	@DisplayName("45. Speculative uncommitted delegate calls should discard removal observations")
	@SuppressWarnings("unchecked")
	void testSpeculativeUncommittedDelegateObservationsAreDiscarded() throws Exception {
		UserMessage msgA = new UserMessage("message-a");
		UserMessage msgB = new UserMessage("message-b");
		AppenderChannel.RemoveIdentifier<Object> removeIndex0 = (el, idx) -> idx == 0 ? 0 : 1;
		AppenderChannel.RemoveIdentifier<Object> removeIndex1 = (el, idx) -> idx == 1 ? 0 : 1;
		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) Speculative APPEND.apply(old, [msgA, RemoveByValue(msgA)]) rejected by returning old -> emits null
		AtomicReference<List<Message>> liveAfterA = new AtomicReference<>();
		KeyStrategy rejectingSpeculativeReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(oldVal, newVal);
			}
			KeyStrategy.APPEND.apply(oldVal, newVal);
			return oldVal;
		};
		StateGraph speculativeGraphA = new StateGraph(() -> Map.of("messages", rejectingSpeculativeReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, RemoveByValue.of(msgA)))))))
			.addNode("verify", (s, c) -> {
				liveAfterA.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsA = speculativeGraphA.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outA = outputsA.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterA.get()).hasSize(1);
		assertThat(liveAfterA.get().get(0)).isSameAs(msgA);
		assertThat(outA.message()).isNull();

		// (b) Speculative removal of msgA discarded before committed removal/reappend of msgB; subsequent removeIndex(1) -> null
		AtomicReference<List<Message>> liveAfterB = new AtomicReference<>();
		KeyStrategy speculativeThenCommitReducer = (oldVal, newVal) -> {
			if (oldVal != null && newVal instanceof List<?> items && items.contains(msgB)) {
				KeyStrategy.APPEND.apply(oldVal, RemoveByValue.of(msgA));
				return KeyStrategy.APPEND.apply(oldVal, newVal);
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph speculativeGraphB = new StateGraph(() -> Map.of("messages", speculativeThenCommitReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA, msgB))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgB, removeIndex1), removeIndex1)))))
			.addNode("verify", (s, c) -> {
				liveAfterB.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsB = speculativeGraphB.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outB = outputsB.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterB.get()).hasSize(1);
		assertThat(liveAfterB.get().get(0)).isSameAs(msgA);
		assertThat(outB.message()).isNull();

		// (c) Chained delegating calls (mid = APPEND(old, removeIndex0); return APPEND(mid, [msgA])) -> emits msgA
		KeyStrategy chainedDelegatingReducer = (oldVal, newVal) -> {
			if ("replace-first".equals(newVal)) {
				Object mid = KeyStrategy.APPEND.apply(oldVal, removeIndex0);
				return KeyStrategy.APPEND.apply(mid, List.of(msgA));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		StateGraph chainedGraph = new StateGraph(() -> Map.of("messages", chainedDelegatingReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA, msgB))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of("replace-first")))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var outputsC = chainedGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outC = outputsC.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(outC.state().value("messages")).contains(List.of(msgB, msgA));
		assertThat(outC.message()).isSameAs(msgA);

		// (d) Speculative MessageIdStrategy call rejected by returning old -> emits null
		UserMessage msgId1 = UserMessage.builder()
			.text("id-1")
			.metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "id-1"))
			.build();
		MessageIdStrategy delegateMsgId = new MessageIdStrategy();
		KeyStrategy rejectingMessageIdReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return delegateMsgId.apply(oldVal, newVal);
			}
			delegateMsgId.apply(oldVal, newVal);
			return oldVal;
		};
		StateGraph speculativeMessageIdGraph = new StateGraph(() -> Map.of("messages", rejectingMessageIdReducer))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgId1))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgId1))))))
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", StateGraph.END);
		var outputsD = speculativeMessageIdGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outD = outputsD.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(outD.message()).isNull();
	}

	@Test
	@DisplayName("46. AppendStrategy(false) subclasses and delegating wrappers should honor distinct first-surviving semantics")
	@SuppressWarnings("unchecked")
	void testDistinctAppendSemanticsHonoredForSubclassesAndDelegatingWrappers() throws Exception {
		UserMessage oldSeed = new UserMessage("old-seed");
		AssistantMessage msgA = new AssistantMessage("dup-a");
		AssistantMessage msgA2 = new AssistantMessage("dup-a");
		AssistantMessage msgA3 = new AssistantMessage("dup-a");
		AssistantMessage msgB = new AssistantMessage("new-b");
		assertThat(msgA2).isEqualTo(msgA).isNotSameAs(msgA);
		assertThat(msgA3).isEqualTo(msgA).isNotSameAs(msgA);

		RunnableConfig valuesConfig = RunnableConfig.builder()
			.streamMode(CompiledGraph.StreamMode.VALUES)
			.build();

		// (a) AppendStrategy(false) subclass inheriting apply(): [msgA, msgB, msgA] commits [oldSeed, msgA, msgB] and emits msgB
		KeyStrategy distinctSubclass = new AppendStrategy(false) {
		};
		AtomicReference<List<Message>> liveAfterA = new AtomicReference<>();
		StateGraph subclassGraph = new StateGraph(() -> Map.of("messages", distinctSubclass))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldSeed))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, msgB, msgA))))))
			.addNode("verify", (s, c) -> {
				liveAfterA.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsA = subclassGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outA = outputsA.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterA.get()).containsExactly(oldSeed, msgA, msgB);
		assertThat(outA.message()).isSameAs(msgB);

		// Value-equal distinct reference variant [msgA, msgB, msgA2] also preserves first surviving msgA
		AtomicReference<List<Message>> liveAfterADistinct = new AtomicReference<>();
		StateGraph subclassDistinctRefGraph = new StateGraph(() -> Map.of("messages", distinctSubclass))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldSeed))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, msgB, msgA2))))))
			.addNode("verify", (s, c) -> {
				liveAfterADistinct.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsADistinct = subclassDistinctRefGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outADistinct = outputsADistinct.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterADistinct.get()).hasSize(3);
		assertThat(liveAfterADistinct.get().get(1)).isSameAs(msgA);
		assertThat(liveAfterADistinct.get().get(2)).isSameAs(msgB);
		assertThat(outADistinct.message()).isSameAs(msgB);

		// (b) Auditing AppendStrategy(false) subclass delegating to super.apply handles collapse without reviving rejected duplicate
		AtomicInteger subclassInvocations = new AtomicInteger();
		KeyStrategy auditingDistinctSubclass = new AppendStrategy(false) {
			@Override
			public Object apply(Object oldVal, Object newVal) {
				subclassInvocations.incrementAndGet();
				return super.apply(oldVal, newVal);
			}
		};
		AtomicReference<List<Message>> liveAfterB = new AtomicReference<>();
		StateGraph auditingSubclassGraph = new StateGraph(() -> Map.of("messages", auditingDistinctSubclass))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(msgA))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(Map.of("messages",
							SequentialUpdates.of(List.of(List.of(msgB), msgA2, List.of(msgA3))))))
			.addNode("verify", (s, c) -> {
				liveAfterB.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsB = auditingSubclassGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outB = outputsB.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(subclassInvocations.get()).isGreaterThanOrEqualTo(3);
		assertThat(liveAfterB.get()).hasSize(2);
		assertThat(liveAfterB.get().get(0)).isSameAs(msgA);
		assertThat(liveAfterB.get().get(1)).isSameAs(msgB);
		assertThat(outB.message()).isSameAs(msgB);

		// (c) Pure lambda delegating to new AppendStrategy(false) inherits distinct first-surviving attribution
		AppendStrategy distinctDelegate = new AppendStrategy(false);
		KeyStrategy delegatingDistinctWrapper = (oldVal, newVal) -> distinctDelegate.apply(oldVal, newVal);
		AtomicReference<List<Message>> liveAfterC = new AtomicReference<>();
		StateGraph delegatingDistinctGraph = new StateGraph(() -> Map.of("messages", delegatingDistinctWrapper))
			.addNode("seed", (s, c) -> CompletableFuture.completedFuture(Map.of("messages", List.of(oldSeed))))
			.addNode("step",
					(s, c) -> CompletableFuture.completedFuture(
							Map.of("messages", SequentialUpdates.of(List.of(List.of(msgA, msgB, msgA))))))
			.addNode("verify", (s, c) -> {
				liveAfterC.set((List<Message>) s.value("messages").orElseThrow());
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge(StateGraph.START, "seed")
			.addEdge("seed", "step")
			.addEdge("step", "verify")
			.addEdge("verify", StateGraph.END);
		var outputsC = delegatingDistinctGraph.compile()
			.stream(Map.of(), valuesConfig)
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> outC = outputsC.stream()
			.filter(o -> "step".equals(o.node()) && o instanceof StreamingOutput<?>)
			.map(o -> (StreamingOutput<?>) o)
			.findFirst()
			.orElseThrow();
		assertThat(liveAfterC.get()).containsExactly(oldSeed, msgA, msgB);
		assertThat(outC.message()).isSameAs(msgB);
	}

	@Test
	void testCopiedAndWrappedDelegateResultsPreserveObservations() throws Exception {
		UserMessage oldSeed = new UserMessage("seed");
		UserMessage msgA = new UserMessage("dup");
		UserMessage msgA2 = new UserMessage("dup");
		UserMessage header = new UserMessage("header");
		AssistantMessage msgB = new AssistantMessage("reply");

		AppendStrategy dedupDelegate = new AppendStrategy(false);

		// (a) Single-step dedup with copied ArrayList must keep first-surviving attribution
		SequentialUpdates singleStepDedupUpdates = SequentialUpdates.of(List.of(List.of(msgA, msgB, msgA)));
		CopiedDelegateOutcome arrayListDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			return applied instanceof List<?> list ? new ArrayList<>(list) : applied;
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(arrayListDedup.liveMessages()).containsExactly(oldSeed, msgA, msgB);
		assertThat(arrayListDedup.liveMessages().get(1)).isSameAs(msgA);
		assertThat(arrayListDedup.emittedOutput().message()).isSameAs(msgB);

		// (b) Immutable List.copyOf and Collections.unmodifiableList preserve both single-step distinct and chained onEnterApply
		SequentialUpdates wrappedDedupUpdates = SequentialUpdates
			.of(List.of(List.of(msgA, msgB, msgA), List.of(msgA2)));
		CopiedDelegateOutcome immutableCopyDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			return applied instanceof List<?> list ? List.copyOf(list) : applied;
		}, List.of(oldSeed), wrappedDedupUpdates);
		assertThat(immutableCopyDedup.liveMessages()).containsExactly(oldSeed, msgA, msgB);
		assertThat(immutableCopyDedup.liveMessages().get(1)).isSameAs(msgA);
		assertThat(immutableCopyDedup.emittedOutput().message()).isSameAs(msgB);

		CopiedDelegateOutcome unmodifiableWrapDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			return applied instanceof List<?> list ? Collections.unmodifiableList(list) : applied;
		}, List.of(oldSeed), wrappedDedupUpdates);
		assertThat(unmodifiableWrapDedup.liveMessages()).containsExactly(oldSeed, msgA, msgB);
		assertThat(unmodifiableWrapDedup.liveMessages().get(1)).isSameAs(msgA);
		assertThat(unmodifiableWrapDedup.emittedOutput().message()).isSameAs(msgB);

		// (c1) Transformed copy with prepended generated header (Codex 4765272589)
		CopiedDelegateOutcome prependedDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> prefixed = new ArrayList<>();
				prefixed.add(header);
				prefixed.addAll(appliedList);
				return prefixed;
			}
			return applied;
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(prependedDedup.liveMessages()).containsExactly(header, oldSeed, msgA, msgB);
		assertThat(prependedDedup.liveMessages().get(2)).isSameAs(msgA);
		assertThat(prependedDedup.emittedOutput().message()).isSameAs(msgB);

		// (c2) Sliding-window trimmed copy with prepended generated header
		CopiedDelegateOutcome windowedDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> windowed = new ArrayList<>();
				windowed.add(header);
				windowed.addAll(appliedList.subList(1, appliedList.size()));
				return windowed;
			}
			return applied;
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(windowedDedup.liveMessages()).containsExactly(header, msgA, msgB);
		assertThat(windowedDedup.liveMessages().get(1)).isSameAs(msgA);
		assertThat(windowedDedup.emittedOutput().message()).isSameAs(msgB);

		// (c3) Chained prefix transform fed into a second delegate removal via branchFor
		CopiedDelegateOutcome chainedRemovalDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> prefixed = new ArrayList<>();
				prefixed.add(header);
				prefixed.addAll(appliedList);
				AppenderChannel.RemoveIdentifier<Object> removeIndex1 = (el, idx) -> idx == 1 ? 0 : -1;
				Object pruned = KeyStrategy.APPEND.apply(prefixed, List.of(removeIndex1));
				return pruned instanceof List<?> prunedList ? new ArrayList<>(prunedList) : pruned;
			}
			return applied;
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(chainedRemovalDedup.liveMessages()).containsExactly(header, msgA, msgB);
		assertThat(chainedRemovalDedup.liveMessages().get(1)).isSameAs(msgA);
		assertThat(chainedRemovalDedup.emittedOutput().message()).isSameAs(msgB);

		// (d1) Copied KeyStrategy.APPEND with counted one-shot RemoveIdentifier
		AtomicInteger removeEvaluationsD1 = new AtomicInteger();
		AtomicInteger matchedIndexD1 = new AtomicInteger();
		AppenderChannel.RemoveIdentifier<Object> removeIndexD1 = (element, index) -> {
			removeEvaluationsD1.incrementAndGet();
			return index == 1 && matchedIndexD1.compareAndSet(0, 1) ? 0 : -1;
		};
		CopiedDelegateOutcome copiedRemoval = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = KeyStrategy.APPEND.apply(oldVal, newVal);
			return applied instanceof List<?> list ? new ArrayList<>(list) : applied;
		}, List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgB, removeIndexD1))));
		assertThat(removeEvaluationsD1.get()).isEqualTo(2);
		assertThat(copiedRemoval.liveMessages()).containsExactly(msgA, msgB);
		assertThat(copiedRemoval.liveMessages().get(1)).isSameAs(msgB);
		assertThat(copiedRemoval.emittedOutput().message()).isSameAs(msgB);

		// (d2) Prefixed transformed KeyStrategy.APPEND with counted one-shot RemoveIdentifier
		AtomicInteger removeEvaluationsD2 = new AtomicInteger();
		AtomicInteger matchedIndexD2 = new AtomicInteger();
		AppenderChannel.RemoveIdentifier<Object> removeIndexD2 = (element, index) -> {
			removeEvaluationsD2.incrementAndGet();
			return index == 1 && matchedIndexD2.compareAndSet(0, 1) ? 0 : -1;
		};
		CopiedDelegateOutcome prefixedRemoval = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = KeyStrategy.APPEND.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> prefixed = new ArrayList<>();
				prefixed.add(header);
				prefixed.addAll(appliedList);
				return prefixed;
			}
			return applied;
		}, List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgB, removeIndexD2))));
		assertThat(removeEvaluationsD2.get()).isEqualTo(2);
		assertThat(prefixedRemoval.liveMessages()).containsExactly(header, msgA, msgB);
		assertThat(prefixedRemoval.liveMessages().get(2)).isSameAs(msgB);
		assertThat(prefixedRemoval.emittedOutput().message()).isSameAs(msgB);

		// (e1) Rejected speculative append returns immutable copy of oldVal -> emits null
		CopiedDelegateOutcome rejectedSpeculativeAppend = runSequentialMessagesGraph((oldVal, newVal) -> {
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && newVal instanceof List<?> updates
					&& updates.contains(msgB)) {
				KeyStrategy.APPEND.apply(oldVal, List.of(msgB));
				return List.copyOf(oldList);
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		}, List.of(msgA), SequentialUpdates.of(List.of(List.of(msgB))));
		assertThat(rejectedSpeculativeAppend.liveMessages()).containsExactly(msgA);
		assertThat(rejectedSpeculativeAppend.emittedOutput().message()).isNull();

		// (e2) Rejected speculative removal must not evict surviving msgB when reducer keeps msgB
		CopiedDelegateOutcome rejectedSpeculativeRemoval = runSequentialMessagesGraph((oldVal, newVal) -> {
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && newVal instanceof List<?> updates
					&& updates.contains(msgB)) {
				AppenderChannel.RemoveIdentifier<Object> removeIndex1 = (el, idx) -> idx == 1 ? 0 : -1;
				KeyStrategy.APPEND.apply(oldVal, List.of(removeIndex1));
				List<Object> prefixed = new ArrayList<>();
				prefixed.add(header);
				prefixed.addAll(oldList);
				return prefixed;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		}, List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgB))));
		assertThat(rejectedSpeculativeRemoval.liveMessages()).containsExactly(header, msgA, msgB);
		assertThat(rejectedSpeculativeRemoval.emittedOutput().message()).isSameAs(header);

		// (e3) Rejected speculative dedup that keeps trailing duplicate msgA must not inherit distinctApplied
		CopiedDelegateOutcome rejectedSpeculativeDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && newVal instanceof List<?> updates
					&& updates.contains(msgA)) {
				dedupDelegate.apply(oldVal, newVal);
				List<Object> manualWithTrailingDup = new ArrayList<>();
				manualWithTrailingDup.add(header);
				manualWithTrailingDup.addAll(oldList);
				manualWithTrailingDup.add(msgA);
				manualWithTrailingDup.add(msgB);
				manualWithTrailingDup.add(msgA);
				return manualWithTrailingDup;
			}
			return dedupDelegate.apply(oldVal, newVal);
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(rejectedSpeculativeDedup.liveMessages()).containsExactly(header, oldSeed, msgA, msgB, msgA);
		assertThat(rejectedSpeculativeDedup.emittedOutput().message()).isSameAs(msgA);
	}

	@Test
	void testReorderedDelegateResultsAndRejectedSameRefResets() throws Exception {
		UserMessage oldSeed = new UserMessage("seed");
		UserMessage msgA = new UserMessage("dup");
		UserMessage header = new UserMessage("header");
		AssistantMessage msgB = new AssistantMessage("reply");

		AppendStrategy dedupDelegate = new AppendStrategy(false);
		SequentialUpdates singleStepDedupUpdates = SequentialUpdates.of(List.of(List.of(msgA, msgB, msgA)));

		// (a) Reversed copy of AppendStrategy(false): [seed] + [msgA, msgB, msgA] -> [msgB, msgA, seed] -> emits msgB
		CopiedDelegateOutcome reversedDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> reversed = new ArrayList<>(appliedList);
				Collections.reverse(reversed);
				return reversed;
			}
			return applied;
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(reversedDedup.liveMessages()).containsExactly(msgB, msgA, oldSeed);
		assertThat(reversedDedup.liveMessages().get(1)).isSameAs(msgA);
		assertThat(reversedDedup.emittedOutput().message()).isSameAs(msgB);

		// (b) Reversed + prefixed, windowed + reversed, and windowed + reversed + prefixed copies preserve msgA & emit msgB
		CopiedDelegateOutcome reversedPrefixedDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> reversed = new ArrayList<>(appliedList);
				Collections.reverse(reversed);
				List<Object> out = new ArrayList<>();
				out.add(header);
				out.addAll(reversed);
				return out;
			}
			return applied;
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(reversedPrefixedDedup.liveMessages()).containsExactly(header, msgB, msgA, oldSeed);
		assertThat(reversedPrefixedDedup.liveMessages().get(2)).isSameAs(msgA);
		assertThat(reversedPrefixedDedup.emittedOutput().message()).isSameAs(msgB);

		CopiedDelegateOutcome windowedReversedDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> windowedReversed = new ArrayList<>(appliedList.subList(1, appliedList.size()));
				Collections.reverse(windowedReversed);
				return windowedReversed;
			}
			return applied;
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(windowedReversedDedup.liveMessages()).containsExactly(msgB, msgA);
		assertThat(windowedReversedDedup.liveMessages().get(1)).isSameAs(msgA);
		assertThat(windowedReversedDedup.emittedOutput().message()).isSameAs(msgB);

		CopiedDelegateOutcome windowedReversedPrefixedDedup = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = dedupDelegate.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> windowedReversed = new ArrayList<>(appliedList.subList(1, appliedList.size()));
				Collections.reverse(windowedReversed);
				List<Object> out = new ArrayList<>();
				out.add(header);
				out.addAll(windowedReversed);
				return out;
			}
			return applied;
		}, List.of(oldSeed), singleStepDedupUpdates);
		assertThat(windowedReversedPrefixedDedup.liveMessages()).containsExactly(header, msgB, msgA);
		assertThat(windowedReversedPrefixedDedup.liveMessages().get(2)).isSameAs(msgA);
		assertThat(windowedReversedPrefixedDedup.emittedOutput().message()).isSameAs(msgB);

		// (c) Reversed copy of KeyStrategy.APPEND with counted one-shot RemoveIdentifier
		AtomicInteger removeEvaluationsC = new AtomicInteger();
		AtomicInteger matchedIndexC = new AtomicInteger();
		AppenderChannel.RemoveIdentifier<Object> removeIndexC = (element, index) -> {
			removeEvaluationsC.incrementAndGet();
			return index == 1 && matchedIndexC.compareAndSet(0, 1) ? 0 : -1;
		};
		CopiedDelegateOutcome reversedRemoval = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = KeyStrategy.APPEND.apply(oldVal, newVal);
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && applied instanceof List<?> appliedList) {
				List<Object> reversed = new ArrayList<>(appliedList);
				Collections.reverse(reversed);
				return reversed;
			}
			return applied;
		}, List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgB, removeIndexC))));
		assertThat(removeEvaluationsC.get()).isEqualTo(2);
		assertThat(reversedRemoval.liveMessages()).containsExactly(msgB, msgA);
		assertThat(reversedRemoval.liveMessages().get(0)).isSameAs(msgB);
		assertThat(reversedRemoval.emittedOutput().message()).isSameAs(msgB);

		// (d) Rejected same-reference ReplaceAllWith with copying first-write-wins custom reducer emits null
		KeyStrategy copyingFirstWriteWins = (oldVal, newVal) -> oldVal != null ? new ArrayList<>((List<?>) oldVal)
				: new ArrayList<>((List<?>) newVal);
		CopiedDelegateOutcome rejectedSameRefSingle = runSequentialMessagesGraph(copyingFirstWriteWins, List.of(msgA),
				SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(msgA)))));
		assertThat(rejectedSameRefSingle.liveMessages()).containsExactly(msgA);
		assertThat(rejectedSameRefSingle.emittedOutput().message()).isNull();

		CopiedDelegateOutcome rejectedSameRefMulti = runSequentialMessagesGraph(copyingFirstWriteWins,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(msgA, msgB)))));
		assertThat(rejectedSameRefMulti.liveMessages()).containsExactly(msgA, msgB);
		assertThat(rejectedSameRefMulti.emittedOutput().message()).isNull();

		// (e) Accepted same-reference ReplaceAllWith([msgA]) on [msgA] emits msgA when acceptance is established
		SequentialUpdates sameRefReset = SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(msgA))));
		CopiedDelegateOutcome acceptedAppendReset = runSequentialMessagesGraph(KeyStrategy.APPEND, List.of(msgA),
				sameRefReset);
		assertThat(acceptedAppendReset.liveMessages()).containsExactly(msgA);
		assertThat(acceptedAppendReset.emittedOutput().message()).isSameAs(msgA);

		CopiedDelegateOutcome acceptedMessageIdReset = runSequentialMessagesGraph(new MessageIdStrategy(), List.of(msgA),
				sameRefReset);
		assertThat(acceptedMessageIdReset.liveMessages()).containsExactly(msgA);
		assertThat(acceptedMessageIdReset.emittedOutput().message()).isSameAs(msgA);

		CopiedDelegateOutcome acceptedCopiedDelegatedReset = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = KeyStrategy.APPEND.apply(oldVal, newVal);
			return applied instanceof List<?> list ? new ArrayList<>(list) : applied;
		}, List.of(msgA), sameRefReset);
		assertThat(acceptedCopiedDelegatedReset.liveMessages()).containsExactly(msgA);
		assertThat(acceptedCopiedDelegatedReset.emittedOutput().message()).isSameAs(msgA);

		CopiedDelegateOutcome acceptedDirectReplaceValues = runSequentialMessagesGraph((oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?> replace) {
				return replace.newValues();
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		}, List.of(msgA), sameRefReset);
		assertThat(acceptedDirectReplaceValues.liveMessages()).containsExactly(msgA);
		assertThat(acceptedDirectReplaceValues.emittedOutput().message()).isSameAs(msgA);

		// (f) Rejected speculative KeyStrategy.APPEND.apply(oldVal, ReplaceAllWith([msgB])) returning immutable oldVal copy emits null
		CopiedDelegateOutcome rejectedSpeculativeReset = runSequentialMessagesGraph((oldVal, newVal) -> {
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && newVal instanceof ReplaceAllWith<?>) {
				KeyStrategy.APPEND.apply(oldVal, ReplaceAllWith.of(List.of(msgB)));
				return List.copyOf(oldList);
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		}, List.of(msgA), SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(msgB)))));
		assertThat(rejectedSpeculativeReset.liveMessages()).containsExactly(msgA);
		assertThat(rejectedSpeculativeReset.emittedOutput().message()).isNull();
	}

	@Test
	void testAcceptedEqualReplacementsWithReplaceStrategy() throws Exception {
		UserMessage msgA = new UserMessage("same-ref");
		AssistantMessage msgB = new AssistantMessage("tail-ref");

		// (a) Built-in KeyStrategy.REPLACE attributes distinct equal-content/same-ref lists and single messages
		CopiedDelegateOutcome builtInSingleEqualReplace = runSequentialMessagesGraph(KeyStrategy.REPLACE, List.of(msgA),
				SequentialUpdates.of(List.of(new ArrayList<>(List.of(msgA)))));
		assertThat(builtInSingleEqualReplace.liveMessages()).containsExactly(msgA);
		assertThat(builtInSingleEqualReplace.liveMessages().get(0)).isSameAs(msgA);
		assertThat(builtInSingleEqualReplace.emittedOutput().message()).isSameAs(msgA);

		CopiedDelegateOutcome builtInMultiEqualReplace = runSequentialMessagesGraph(KeyStrategy.REPLACE,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(new ArrayList<>(List.of(msgA, msgB)))));
		assertThat(builtInMultiEqualReplace.liveMessages()).containsExactly(msgA, msgB);
		assertThat(builtInMultiEqualReplace.liveMessages().get(1)).isSameAs(msgB);
		assertThat(builtInMultiEqualReplace.emittedOutput().message()).isSameAs(msgB);

		CopiedDelegateOutcome builtInDirectMessageReplace = runSequentialMessagesGraph(KeyStrategy.REPLACE, msgA,
				SequentialUpdates.of(List.of(msgA)));
		assertThat(builtInDirectMessageReplace.liveMessages()).containsExactly(msgA);
		assertThat(builtInDirectMessageReplace.emittedOutput().message()).isSameAs(msgA);

		CopiedDelegateOutcome builtInClearedAfterReplace = runSequentialMessagesGraph(KeyStrategy.REPLACE,
				List.of(msgA), SequentialUpdates.of(List.of(List.of(msgA), List.of())));
		assertThat(builtInClearedAfterReplace.liveMessages()).isEmpty();
		assertThat(builtInClearedAfterReplace.emittedOutput().message()).isNull();

		// (b) Delegating and custom replace reducers attribute accepted same-reference replacements
		SequentialUpdates distinctSameRefStep = SequentialUpdates.of(List.of(new ArrayList<>(List.of(msgA))));
		CopiedDelegateOutcome copiedReplaceWrapper = runSequentialMessagesGraph((oldVal, newVal) -> {
			Object applied = KeyStrategy.REPLACE.apply(oldVal, newVal);
			return applied instanceof List<?> list ? new ArrayList<>(list) : applied;
		}, List.of(msgA), distinctSameRefStep);
		assertThat(copiedReplaceWrapper.liveMessages()).containsExactly(msgA);
		assertThat(copiedReplaceWrapper.emittedOutput().message()).isSameAs(msgA);

		AtomicInteger replaceSubclassCalls = new AtomicInteger();
		KeyStrategy auditingReplaceSubclass = new ReplaceStrategy() {
			@Override
			public Object apply(Object oldVal, Object newVal) {
				replaceSubclassCalls.incrementAndGet();
				return super.apply(oldVal, newVal);
			}
		};
		CopiedDelegateOutcome subclassReplace = runSequentialMessagesGraph(auditingReplaceSubclass, List.of(msgA),
				distinctSameRefStep);
		assertThat(replaceSubclassCalls.get()).isGreaterThanOrEqualTo(2);
		assertThat(subclassReplace.liveMessages()).containsExactly(msgA);
		assertThat(subclassReplace.emittedOutput().message()).isSameAs(msgA);

		CopiedDelegateOutcome lambdaDirectReplace = runSequentialMessagesGraph((oldVal, newVal) -> newVal,
				List.of(msgA), distinctSameRefStep);
		assertThat(lambdaDirectReplace.liveMessages()).containsExactly(msgA);
		assertThat(lambdaDirectReplace.emittedOutput().message()).isSameAs(msgA);

		// (c) Rejecting custom reducers and rejected speculative REPLACE calls still emit null
		KeyStrategy copyingFirstWriteWins = (oldVal, newVal) -> oldVal != null ? new ArrayList<>((List<?>) oldVal)
				: new ArrayList<>((List<?>) newVal);
		CopiedDelegateOutcome rejectedEqualCopy = runSequentialMessagesGraph(copyingFirstWriteWins, List.of(msgA),
				distinctSameRefStep);
		assertThat(rejectedEqualCopy.liveMessages()).containsExactly(msgA);
		assertThat(rejectedEqualCopy.emittedOutput().message()).isNull();

		CopiedDelegateOutcome rejectedSpeculativeReplace = runSequentialMessagesGraph((oldVal, newVal) -> {
			if (oldVal instanceof List<?> oldList && !oldList.isEmpty() && newVal instanceof List<?> updates
					&& updates.equals(List.of(msgA))) {
				KeyStrategy.REPLACE.apply(oldVal, List.of(msgB));
				return List.copyOf(oldList);
			}
			return KeyStrategy.REPLACE.apply(oldVal, newVal);
		}, List.of(msgA), distinctSameRefStep);
		assertThat(rejectedSpeculativeReplace.liveMessages()).containsExactly(msgA);
		assertThat(rejectedSpeculativeReplace.emittedOutput().message()).isNull();
	}

	@Test
	void testRejectedReorderedResetsAndOptionalHistories() throws Exception {
		UserMessage msgA = new UserMessage("old-a");
		UserMessage header = new UserMessage("generated-header");
		AssistantMessage msgB = new AssistantMessage("old-b");
		AssistantMessage msgOther = new AssistantMessage("not-present");

		// (a1) Reordered [msgA, msgB] -> [msgB, msgA] ignoring ReplaceAllWith([msgA]) emits null
		KeyStrategy reorderRejectingReset = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?>) {
				List<Object> reordered = new ArrayList<>((List<?>) oldVal);
				Collections.reverse(reordered);
				return reordered;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome reorderedRejected = runSequentialMessagesGraph(reorderRejectingReset,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(msgA)))));
		assertThat(reorderedRejected.liveMessages()).containsExactly(msgB, msgA);
		assertThat(reorderedRejected.emittedOutput().message()).isNull();

		// (a2) Filtered [msgA, msgB] -> [msgA] ignoring ReplaceAllWith([msgA]) emits null
		KeyStrategy filterRejectingReset = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?>) {
				return new ArrayList<>(List.of(((List<?>) oldVal).get(0)));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome filteredRejected = runSequentialMessagesGraph(filterRejectingReset,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(msgA)))));
		assertThat(filteredRejected.liveMessages()).containsExactly(msgA);
		assertThat(filteredRejected.emittedOutput().message()).isNull();

		// (a3) Reordered + generated prefix [msgA, msgB] -> [header, msgB, msgA] ignoring ReplaceAllWith([msgA]) emits header
		KeyStrategy reorderPrefixRejectingReset = (oldVal, newVal) -> {
			if (newVal instanceof ReplaceAllWith<?>) {
				List<Object> reordered = new ArrayList<>((List<?>) oldVal);
				Collections.reverse(reordered);
				List<Object> out = new ArrayList<>();
				out.add(header);
				out.addAll(reordered);
				return out;
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome reorderedWithHeader = runSequentialMessagesGraph(reorderPrefixRejectingReset,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(ReplaceAllWith.of(List.of(msgA)))));
		assertThat(reorderedWithHeader.liveMessages()).containsExactly(header, msgB, msgA);
		assertThat(reorderedWithHeader.emittedOutput().message()).isSameAs(header);

		// (a4) Two-step batch: Step 1 appends msgB, Step 2 ignores ReplaceAllWith([msgA]) via [msgB, msgA] -> emits msgB
		CopiedDelegateOutcome appendThenRejectedReorder = runSequentialMessagesGraph(reorderRejectingReset,
				List.of(msgA), SequentialUpdates.of(List.of(List.of(msgB), ReplaceAllWith.of(List.of(msgA)))));
		assertThat(appendThenRejectedReorder.liveMessages()).containsExactly(msgB, msgA);
		assertThat(appendThenRejectedReorder.emittedOutput().message()).isSameAs(msgB);

		// (b1)-(b4) Optional-wrapped pre-batch histories in OverAllState via streamFromInitialNode
		CopiedDelegateOutcome optionalEmptyNoop = runSequentialFromOptionalHistory(KeyStrategy.APPEND, List.of(msgA),
				SequentialUpdates.of(List.of(List.of())));
		assertThat(optionalEmptyNoop.liveMessages()).containsExactly(msgA);
		assertThat(optionalEmptyNoop.emittedOutput().message()).isNull();

		CopiedDelegateOutcome optionalUnmatchedRemove = runSequentialFromOptionalHistory(KeyStrategy.APPEND,
				List.of(msgA), SequentialUpdates.of(List.of(RemoveByValue.of(msgOther))));
		assertThat(optionalUnmatchedRemove.liveMessages()).containsExactly(msgA);
		assertThat(optionalUnmatchedRemove.emittedOutput().message()).isNull();

		CopiedDelegateOutcome optionalAppendNew = runSequentialFromOptionalHistory(KeyStrategy.APPEND, List.of(msgA),
				SequentialUpdates.of(List.of(List.of(msgB))));
		assertThat(optionalAppendNew.liveMessages()).containsExactly(msgA, msgB);
		assertThat(optionalAppendNew.emittedOutput().message()).isSameAs(msgB);

		CopiedDelegateOutcome optionalDistinctDup = runSequentialFromOptionalHistory(new AppendStrategy(false),
				List.of(msgA), SequentialUpdates.of(List.of(List.of(msgA))));
		assertThat(optionalDistinctDup.liveMessages()).containsExactly(msgA);
		assertThat(optionalDistinctDup.emittedOutput().message()).isNull();
	}

	@Test
	void testCustomTrimmingDoesNotRefreshRejectedDuplicateCandidate() throws Exception {
		UserMessage msgA = new UserMessage("dup-a");
		UserMessage msgA2 = new UserMessage("dup-a");
		AssistantMessage msgB = new AssistantMessage("other-b");
		AssistantMessage msgC = new AssistantMessage("other-c");

		// (a) [msgA, msgB] + [msgA] -> [msgA] (trims msgB, rejects duplicate msgA) emits null
		KeyStrategy trimBKeepOldAReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgA));
		};
		CopiedDelegateOutcome trimmedBRejectedA = runSequentialMessagesAfterSeedNode(trimBKeepOldAReducer,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgA))));
		assertThat(trimmedBRejectedA.liveMessages()).containsExactly(msgA);
		assertThat(trimmedBRejectedA.emittedOutput().message()).isNull();

		// (b) [msgA, msgB] + [msgB] -> [msgB] (trims msgA, rejects duplicate msgB) emits null
		KeyStrategy trimAKeepOldBReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgB));
		};
		CopiedDelegateOutcome trimmedARejectedB = runSequentialMessagesAfterSeedNode(trimAKeepOldBReducer,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgB))));
		assertThat(trimmedARejectedB.liveMessages()).containsExactly(msgB);
		assertThat(trimmedARejectedB.emittedOutput().message()).isNull();

		// (c) [msgA, msgB] + [msgA2] -> [msgA2] (accepts new reference msgA2, trims msgB) emits msgA2
		KeyStrategy trimBAcceptNewAReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgA2));
		};
		CopiedDelegateOutcome trimmedBAcceptedA2 = runSequentialMessagesAfterSeedNode(trimBAcceptNewAReducer,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgA2))));
		assertThat(trimmedBAcceptedA2.liveMessages()).containsExactly(msgA2);
		assertThat(trimmedBAcceptedA2.emittedOutput().message()).isSameAs(msgA2);

		// (d1) [msgA, msgB] + [msgC, msgA] -> [msgC, msgA] (trims msgB, prepends msgC, rejects old msgA) emits msgC
		KeyStrategy trimBPrependCKeepOldAReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgC, msgA));
		};
		CopiedDelegateOutcome prependedCRejectedA = runSequentialMessagesAfterSeedNode(trimBPrependCKeepOldAReducer,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgC, msgA))));
		assertThat(prependedCRejectedA.liveMessages()).containsExactly(msgC, msgA);
		assertThat(prependedCRejectedA.emittedOutput().message()).isSameAs(msgC);

		// (d2) Two-step [List.of(msgA, msgC), RemoveByValue(msgC)] from [msgA, msgB]: msgA stays at order 0 -> emits null
		KeyStrategy trimBAppendCThenRemoveReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			if (newVal instanceof List<?>) {
				return new ArrayList<>(List.of(msgA, msgC));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome retainedAOrderZero = runSequentialMessagesAfterSeedNode(trimBAppendCThenRemoveReducer,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgA, msgC), RemoveByValue.of(msgC))));
		assertThat(retainedAOrderZero.liveMessages()).containsExactly(msgA);
		assertThat(retainedAOrderZero.emittedOutput().message()).isNull();

		// (e) [msgA, msgB, msgC] + [msgA] -> [msgA, msgC, msgB] (unrelated swap of msgB/msgC while rejecting msgA) emits null
		KeyStrategy swapUnrelatedTailReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgA, msgC, msgB));
		};
		CopiedDelegateOutcome unrelatedSwap = runSequentialMessagesAfterSeedNode(swapUnrelatedTailReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA))));
		assertThat(unrelatedSwap.liveMessages()).containsExactly(msgA, msgC, msgB);
		assertThat(unrelatedSwap.emittedOutput().message()).isNull();

		// (f) [msgA, msgB, msgA] + [msgA] -> [msgA, msgB] (trims trailing duplicate while rejecting msgA) emits null
		KeyStrategy trimTrailingDupReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgA, msgB));
		};
		CopiedDelegateOutcome trimmedTrailingDup = runSequentialMessagesAfterSeedNode(trimTrailingDupReducer,
				List.of(msgA, msgB, msgA), SequentialUpdates.of(List.of(List.of(msgA))));
		assertThat(trimmedTrailingDup.liveMessages()).containsExactly(msgA, msgB);
		assertThat(trimmedTrailingDup.emittedOutput().message()).isNull();

		// (g) [msgA, msgB] + [msgA2] -> [msgB, msgA] (rejects distinct msgA2, reverses surviving old refs) emits null
		KeyStrategy rejectDistinctReverseReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgB, msgA));
		};
		CopiedDelegateOutcome rejectedDistinctReversed = runSequentialMessagesAfterSeedNode(rejectDistinctReverseReducer,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgA2))));
		assertThat(rejectedDistinctReversed.liveMessages()).containsExactly(msgB, msgA);
		assertThat(rejectedDistinctReversed.emittedOutput().message()).isNull();

		// (h1) Bounded window [msgA, msgB, msgC] + [msgA] -> [msgC, msgA] emits msgA
		KeyStrategy boundedLastTwoAReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgC, msgA));
		};
		CopiedDelegateOutcome boundedRefresh = runSequentialMessagesAfterSeedNode(boundedLastTwoAReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA))));
		assertThat(boundedRefresh.liveMessages()).containsExactly(msgC, msgA);
		assertThat(boundedRefresh.emittedOutput().message()).isSameAs(msgA);

		// (h2) Multi-copy shift [msgA, msgA, msgB] + [msgA] -> [msgA, msgB, msgA] emits msgA
		KeyStrategy multiCopyShiftReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgA, msgB, msgA));
		};
		CopiedDelegateOutcome multiCopyShift = runSequentialMessagesAfterSeedNode(multiCopyShiftReducer,
				List.of(msgA, msgA, msgB), SequentialUpdates.of(List.of(List.of(msgA))));
		assertThat(multiCopyShift.liveMessages()).containsExactly(msgA, msgB, msgA);
		assertThat(multiCopyShift.emittedOutput().message()).isSameAs(msgA);

		// (h3) Two-element LRU swap [msgA, msgB] + [msgB, msgA] -> [msgB, msgA] emits msgA
		KeyStrategy lruSwapReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgB, msgA));
		};
		CopiedDelegateOutcome lruSwap = runSequentialMessagesAfterSeedNode(lruSwapReducer,
				List.of(msgA, msgB), SequentialUpdates.of(List.of(List.of(msgB, msgA))));
		assertThat(lruSwap.liveMessages()).containsExactly(msgB, msgA);
		assertThat(lruSwap.emittedOutput().message()).isSameAs(msgA);
	}

	@Test
	void testMultiCandidateMixedAcceptRejectDoesNotRefreshRejectedSibling() throws Exception {
		UserMessage msgA = new UserMessage("cand-a");
		AssistantMessage msgB = new AssistantMessage("cand-b");
		AssistantMessage msgC = new AssistantMessage("anchor-c");

		// (a) [msgA, msgB, msgC] + [msgA, msgB] -> [msgB, msgC, msgA] (accepts only msgA, rejects msgB) emits msgA
		KeyStrategy acceptOnlyAToTailReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgB, msgC, msgA));
		};
		CopiedDelegateOutcome onlyAAccepted = runSequentialMessagesAfterSeedNode(acceptOnlyAToTailReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA, msgB))));
		assertThat(onlyAAccepted.liveMessages()).containsExactly(msgB, msgC, msgA);
		assertThat(onlyAAccepted.emittedOutput().message()).isSameAs(msgA);

		// (b) Step 1 produces [msgB, msgC, msgA], step 2 removes msgA -> leaves [msgB, msgC] and emits null
		KeyStrategy acceptOnlyAThenDelegateRemoveReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			if (newVal instanceof List<?>) {
				return new ArrayList<>(List.of(msgB, msgC, msgA));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome removedAcceptedA = runSequentialMessagesAfterSeedNode(
				acceptOnlyAThenDelegateRemoveReducer, List.of(msgA, msgB, msgC),
				SequentialUpdates.of(List.of(List.of(msgA, msgB), RemoveByValue.of(msgA))));
		assertThat(removedAcceptedA.liveMessages()).containsExactly(msgB, msgC);
		assertThat(removedAcceptedA.emittedOutput().message()).isNull();

		// (c) [msgA, msgB, msgC] + [msgA, msgB, msgC] -> [msgB, msgC, msgA] (no non-step anchor) emits msgA
		CopiedDelegateOutcome allInStepOnlyAAccepted = runSequentialMessagesAfterSeedNode(acceptOnlyAToTailReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA, msgB, msgC))));
		assertThat(allInStepOnlyAAccepted.liveMessages()).containsExactly(msgB, msgC, msgA);
		assertThat(allInStepOnlyAAccepted.emittedOutput().message()).isSameAs(msgA);

		// (d) [msgA, msgB, msgC] + [msgA, msgB] -> [msgB, msgA] honors step update order and emits msgB
		KeyStrategy acceptATrimCReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgB, msgA));
		};
		CopiedDelegateOutcome trimmedCAcceptedA = runSequentialMessagesAfterSeedNode(acceptATrimCReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA, msgB))));
		assertThat(trimmedCAcceptedA.liveMessages()).containsExactly(msgB, msgA);
		assertThat(trimmedCAcceptedA.emittedOutput().message()).isSameAs(msgB);

		// (e) [msgA, msgB] + [msgA, msgB] -> [msgB, msgA, msgA] (accepts duplicate msgA, rejects msgB) emits msgA
		KeyStrategy appendDuplicateARejectBReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgB, msgA, msgA));
		};
		CopiedDelegateOutcome duplicateAAddedRejectedB = runSequentialMessagesAfterSeedNode(
				appendDuplicateARejectBReducer, List.of(msgA, msgB),
				SequentialUpdates.of(List.of(List.of(msgA, msgB))));
		assertThat(duplicateAAddedRejectedB.liveMessages()).containsExactly(msgB, msgA, msgA);
		assertThat(duplicateAAddedRejectedB.emittedOutput().message()).isSameAs(msgA);

		// (f) [msgA, msgB, msgC] + [msgA, msgB] -> [msgC, msgA, msgB] (both invert past msgC) emits msgB
		KeyStrategy boundedMoveABPastCReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgC, msgA, msgB));
		};
		CopiedDelegateOutcome bothAcceptedPastC = runSequentialMessagesAfterSeedNode(boundedMoveABPastCReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA, msgB))));
		assertThat(bothAcceptedPastC.liveMessages()).containsExactly(msgC, msgA, msgB);
		assertThat(bothAcceptedPastC.emittedOutput().message()).isSameAs(msgB);

		// (g) [msgA, msgA, msgB, msgC] + [msgA, msgB] -> [msgA, msgB, msgC, msgA] emits msgA
		KeyStrategy multiCopyMoveOneAToTailReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgA, msgB, msgC, msgA));
		};
		CopiedDelegateOutcome multiCopyAcceptedA = runSequentialMessagesAfterSeedNode(multiCopyMoveOneAToTailReducer,
				List.of(msgA, msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA, msgB))));
		assertThat(multiCopyAcceptedA.liveMessages()).containsExactly(msgA, msgB, msgC, msgA);
		assertThat(multiCopyAcceptedA.emittedOutput().message()).isSameAs(msgA);

		// (h) Move-to-front in step order: [msgA, msgB, msgC] + [msgA, msgB] -> [msgB, msgA, msgC] emits msgB
		KeyStrategy moveToFrontStepOrderReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgB, msgA, msgC));
		};
		CopiedDelegateOutcome moveToFrontOutcome = runSequentialMessagesAfterSeedNode(moveToFrontStepOrderReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA, msgB))));
		assertThat(moveToFrontOutcome.liveMessages()).containsExactly(msgB, msgA, msgC);
		assertThat(moveToFrontOutcome.emittedOutput().message()).isSameAs(msgB);

		// (i) Move-to-front mixed accept/reject with non-step anchor msgA: [msgA, msgB, msgC] + [msgB, msgC] -> [msgC, msgA, msgB] emits msgC
		KeyStrategy acceptOnlyCToFrontReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			if (newVal instanceof List<?>) {
				return new ArrayList<>(List.of(msgC, msgA, msgB));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome moveOnlyCToFront = runSequentialMessagesAfterSeedNode(acceptOnlyCToFrontReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgB, msgC))));
		assertThat(moveOnlyCToFront.liveMessages()).containsExactly(msgC, msgA, msgB);
		assertThat(moveOnlyCToFront.emittedOutput().message()).isSameAs(msgC);

		CopiedDelegateOutcome removedAcceptedCFromFront = runSequentialMessagesAfterSeedNode(acceptOnlyCToFrontReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgB, msgC), RemoveByValue.of(msgC))));
		assertThat(removedAcceptedCFromFront.liveMessages()).containsExactly(msgA, msgB);
		assertThat(removedAcceptedCFromFront.emittedOutput().message()).isNull();

		// (j) All-in-step single move-to-front: [msgA, msgB, msgC] + [msgA, msgB, msgC] -> [msgC, msgA, msgB] emits msgC
		KeyStrategy allInStepMoveCToFrontReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgC, msgA, msgB));
		};
		CopiedDelegateOutcome allInStepMoveC = runSequentialMessagesAfterSeedNode(allInStepMoveCToFrontReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA, msgB, msgC))));
		assertThat(allInStepMoveC.liveMessages()).containsExactly(msgC, msgA, msgB);
		assertThat(allInStepMoveC.emittedOutput().message()).isSameAs(msgC);

		// (k) Full reversal in both directions honors last step update
		KeyStrategy fullReversalReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			return new ArrayList<>(List.of(msgC, msgB, msgA));
		};
		CopiedDelegateOutcome fullReversalFront = runSequentialMessagesAfterSeedNode(fullReversalReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgA, msgB, msgC))));
		assertThat(fullReversalFront.liveMessages()).containsExactly(msgC, msgB, msgA);
		assertThat(fullReversalFront.emittedOutput().message()).isSameAs(msgC);

		CopiedDelegateOutcome fullReversalTail = runSequentialMessagesAfterSeedNode(fullReversalReducer,
				List.of(msgA, msgB, msgC), SequentialUpdates.of(List.of(List.of(msgC, msgB, msgA))));
		assertThat(fullReversalTail.liveMessages()).containsExactly(msgC, msgB, msgA);
		assertThat(fullReversalTail.emittedOutput().message()).isSameAs(msgA);

		// (l) Move-to-front [msgA, msgB] -> [msgB, msgA, msgC] followed by RemoveByValue(msgB) preserves msgA provenance
		KeyStrategy moveToFrontThenDelegateReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			if (newVal instanceof List<?>) {
				return new ArrayList<>(List.of(msgB, msgA, msgC));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome removedLastMoveToFront = runSequentialMessagesAfterSeedNode(
				moveToFrontThenDelegateReducer, List.of(msgA, msgB, msgC),
				SequentialUpdates.of(List.of(List.of(msgA, msgB), RemoveByValue.of(msgB))));
		assertThat(removedLastMoveToFront.liveMessages()).containsExactly(msgA, msgC);
		assertThat(removedLastMoveToFront.emittedOutput().message()).isSameAs(msgA);

		// (m) Full reversal [msgA, msgB, msgC] -> [msgC, msgB, msgA] followed by RemoveByValue(msgC) emits msgB
		KeyStrategy fullReversalThenDelegateReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			if (newVal instanceof List<?>) {
				return new ArrayList<>(List.of(msgC, msgB, msgA));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome removedReversedHead = runSequentialMessagesAfterSeedNode(
				fullReversalThenDelegateReducer, List.of(msgA, msgB, msgC),
				SequentialUpdates.of(List.of(List.of(msgA, msgB, msgC), RemoveByValue.of(msgC))));
		assertThat(removedReversedHead.liveMessages()).containsExactly(msgB, msgA);
		assertThat(removedReversedHead.emittedOutput().message()).isSameAs(msgB);

		// (n) Partial swap [msgA, msgB, msgC, msgD] -> [msgB, msgA, msgC, msgD] leaves rejected msgC at order 0
		UserMessage msgD = new UserMessage("anchor-d");
		KeyStrategy swapABKeepCRejectedReducer = (oldVal, newVal) -> {
			if (oldVal == null) {
				return KeyStrategy.APPEND.apply(null, newVal);
			}
			if (newVal instanceof List<?> incoming && incoming.equals(List.of(msgA, msgB, msgC))) {
				return new ArrayList<>(List.of(msgB, msgA, msgC, msgD));
			}
			return KeyStrategy.APPEND.apply(oldVal, newVal);
		};
		CopiedDelegateOutcome partialSwapRejectedC = runSequentialMessagesAfterSeedNode(swapABKeepCRejectedReducer,
				List.of(msgA, msgB, msgC, msgD),
				SequentialUpdates.of(List.of(List.of(msgA, msgB, msgC),
						List.of(RemoveByValue.of(msgA), RemoveByValue.of(msgB)))));
		assertThat(partialSwapRejectedC.liveMessages()).containsExactly(msgC, msgD);
		assertThat(partialSwapRejectedC.emittedOutput().message()).isNull();
	}

	private CopiedDelegateOutcome runSequentialFromOptionalHistory(KeyStrategy strategy, List<Message> history,
			SequentialUpdates updates) throws Exception {
		OverAllState initialState = new OverAllState(new HashMap<>(Map.of("messages", Optional.of(history))));
		initialState.registerKeyAndStrategy("messages", strategy);
		return executeSequentialMessagesGraph(null, updates, null, initialState, null);
	}

	private CopiedDelegateOutcome runSequentialMessagesGraph(KeyStrategy strategy, Object initialMessages,
			SequentialUpdates updates) throws Exception {
		return executeSequentialMessagesGraph(strategy, updates, initialMessages, null, null);
	}

	private CopiedDelegateOutcome runSequentialMessagesAfterSeedNode(KeyStrategy strategy, List<?> seededMessages,
			SequentialUpdates updates) throws Exception {
		return executeSequentialMessagesGraph(strategy, updates, null, null, seededMessages);
	}

	private CopiedDelegateOutcome executeSequentialMessagesGraph(KeyStrategy strategy, SequentialUpdates updates,
			Object initialMessages, OverAllState initialState, List<?> seededMessages) throws Exception {
		AtomicReference<List<Object>> liveAfter = new AtomicReference<>();
		StateGraph builder = (strategy != null ? new StateGraph(() -> Map.of("messages", strategy)) : new StateGraph())
			.addNode("emit", state -> CompletableFuture.completedFuture(Map.of("messages", updates)))
			.addNode("observe", state -> {
				Object current = state.value("messages").orElse(null);
				liveAfter.set(current instanceof List<?> list ? new ArrayList<>(list)
						: (current == null ? List.of() : List.of(current)));
				return CompletableFuture.completedFuture(Map.of());
			})
			.addEdge("emit", "observe")
			.addEdge("observe", StateGraph.END);
		if (seededMessages != null) {
			builder.addNode("seed",
					state -> CompletableFuture.completedFuture(Map.of("messages", new ArrayList<>(seededMessages))))
				.addEdge(StateGraph.START, "seed")
				.addEdge("seed", "emit");
		}
		else {
			builder.addEdge(StateGraph.START, "emit");
		}
		CompiledGraph graph = builder.compile();
		RunnableConfig valuesConfig = RunnableConfig.builder().streamMode(CompiledGraph.StreamMode.VALUES).build();
		Map<String, Object> streamInputs = initialMessages != null ? Map.of("messages", initialMessages) : Map.of();
		List<?> outputs = (initialState != null
				? graph.streamFromInitialNode(initialState, valuesConfig)
				: graph.stream(streamInputs, valuesConfig))
			.collectList()
			.block(Duration.ofSeconds(5));
		StreamingOutput<?> emitted = outputs.stream()
			.filter(StreamingOutput.class::isInstance)
			.map(output -> (StreamingOutput<?>) output)
			.filter(output -> "emit".equals(output.node()))
			.findFirst()
			.orElseThrow();
		return new CopiedDelegateOutcome(liveAfter.get(), emitted);
	}

	private record CopiedDelegateOutcome(List<Object> liveMessages, StreamingOutput<?> emittedOutput) {

	}

	// Helper methods

	private ToolCallback createStateWritingTool(String name, String stateKey, String stateValue) {
		return new StateWritingSyncTool(name, stateKey, stateValue);
	}

	private AsyncToolCallback createTimeoutAsyncTool(String name, Duration executionTime) {
		return new TimeoutAsyncTool(name, executionTime);
	}

	private AsyncToolCallback createStateWritingAsyncTool(String name, String stateKey, String stateValue) {
		return new StateWritingAsyncTool(name, stateKey, stateValue);
	}

	private AssistantMessage.ToolCall createToolCall(String id, String name, String arguments) {
		return new AssistantMessage.ToolCall(id, "function", name, arguments);
	}

	private AssistantMessage createAssistantMessageWithToolCalls(AssistantMessage.ToolCall... toolCalls) {
		return AssistantMessage.builder().content("").toolCalls(List.of(toolCalls)).build();
	}

	private OverAllState createStateWithMessages(Message... messages) {
		Map<String, Object> stateData = new HashMap<>();
		stateData.put("messages", new ArrayList<>(List.of(messages)));
		return new OverAllState(stateData);
	}

	/**
	 * A sync tool that writes state to the update map.
	 */
	private static class StateWritingSyncTool implements ToolCallback, StateAwareToolCallback {

		private final String name;

		private final String stateKey;

		private final Object stateValue;

		StateWritingSyncTool(String name, String stateKey, Object stateValue) {
			this.name = name;
			this.stateKey = stateKey;
			this.stateValue = stateValue;
		}

		@Override
		public ToolDefinition getToolDefinition() {
			return ToolDefinition.builder()
				.name(name)
				.description("Test tool")
				.inputSchema("{\"type\":\"object\",\"properties\":{}}")
				.build();
		}

		@Override
		@SuppressWarnings("unchecked")
		public String call(String toolInput, ToolContext toolContext) {
			// Write state to the update map
			Map<String, Object> updateMap = (Map<String, Object>) toolContext.getContext()
				.get(AGENT_STATE_FOR_UPDATE_CONTEXT_KEY);
			if (updateMap != null) {
				updateMap.put(stateKey, stateValue);
			}
			return "Success: " + name;
		}

		@Override
		public String call(String toolInput) {
			return call(toolInput, new ToolContext(Map.of()));
		}

	}

	/**
	 * An async tool that deliberately takes longer than the timeout.
	 */
	private static class TimeoutAsyncTool implements AsyncToolCallback, StateAwareToolCallback {

		private final String name;

		private final Duration executionTime;

		TimeoutAsyncTool(String name, Duration executionTime) {
			this.name = name;
			this.executionTime = executionTime;
		}

		@Override
		public ToolDefinition getToolDefinition() {
			return ToolDefinition.builder()
				.name(name)
				.description("Timeout test tool")
				.inputSchema("{\"type\":\"object\",\"properties\":{}}")
				.build();
		}

		@Override
		public String call(String toolInput, ToolContext toolContext) {
			throw new UnsupportedOperationException("Use callAsync instead");
		}

		@Override
		public String call(String toolInput) {
			throw new UnsupportedOperationException("Use callAsync instead");
		}

		@Override
		public CompletableFuture<String> callAsync(String toolInput, ToolContext toolContext) {
			return CompletableFuture.supplyAsync(() -> {
				try {
					Thread.sleep(executionTime.toMillis());
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return "Completed: " + name;
			});
		}

		@Override
		public Duration getTimeout() {
			// Return a short timeout so the tool will timeout quickly
			// (This timeout is used by executeAsyncTool)
			return Duration.ofMillis(100);
		}

	}

	/**
	 * An async tool that writes state and completes quickly.
	 */
	private static class StateWritingAsyncTool implements AsyncToolCallback, StateAwareToolCallback {

		private final String name;

		private final String stateKey;

		private final String stateValue;

		StateWritingAsyncTool(String name, String stateKey, String stateValue) {
			this.name = name;
			this.stateKey = stateKey;
			this.stateValue = stateValue;
		}

		@Override
		public ToolDefinition getToolDefinition() {
			return ToolDefinition.builder()
				.name(name)
				.description("State writing async tool")
				.inputSchema("{\"type\":\"object\",\"properties\":{}}")
				.build();
		}

		@Override
		public String call(String toolInput, ToolContext toolContext) {
			throw new UnsupportedOperationException("Use callAsync instead");
		}

		@Override
		public String call(String toolInput) {
			throw new UnsupportedOperationException("Use callAsync instead");
		}

		@Override
		@SuppressWarnings("unchecked")
		public CompletableFuture<String> callAsync(String toolInput, ToolContext toolContext) {
			// Write state to the update map
			Map<String, Object> updateMap = (Map<String, Object>) toolContext.getContext()
				.get(AGENT_STATE_FOR_UPDATE_CONTEXT_KEY);
			if (updateMap != null) {
				updateMap.put(stateKey, stateValue);
			}
			return CompletableFuture.completedFuture("Success: " + name);
		}

		@Override
		public Duration getTimeout() {
			return Duration.ofSeconds(30);
		}

	}

	private static class SentinelRemovingReducer implements CheckpointDeltaReducer {

		@Override
		public String checkpointReducerId() {
			return "sentinel-remove";
		}

		@Override
		public Object apply(Object oldValue, Object newValue) {
			if ("delete".equals(newValue)) {
				return OverAllState.MARK_FOR_REMOVAL;
			}
			return oldValue == null ? newValue : oldValue + ":" + newValue;
		}

	}

}
