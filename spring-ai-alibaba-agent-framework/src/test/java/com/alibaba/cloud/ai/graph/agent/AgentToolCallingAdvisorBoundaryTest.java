/*
 * Copyright 2026-2027 the original author or authors.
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

package com.alibaba.cloud.ai.graph.agent;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.TaskAttemptEvent;
import com.alibaba.cloud.ai.graph.action.AsyncCommandAction;
import com.alibaba.cloud.ai.graph.action.AsyncMultiCommandAction;
import com.alibaba.cloud.ai.graph.action.Command;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.action.Send;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.agent.hook.hip.ToolConfig;
import com.alibaba.cloud.ai.graph.agent.hook.toolcalllimit.ToolCallLimitHook;
import com.alibaba.cloud.ai.graph.agent.hook.toolcalllimit.ToolCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.toolretry.ToolRetryInterceptor;
import com.alibaba.cloud.ai.graph.agent.tool.CancellableAsyncToolCallback;
import com.alibaba.cloud.ai.graph.agent.tool.CancellationToken;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.alibaba.cloud.ai.graph.utils.FinishReasonMetadata;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;
import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;

class AgentToolCallingAdvisorBoundaryTest {

	@Test
	void parentListenerReceivesNestedAgentToolAttemptsWithTheirNodePath() throws Exception {
		var events = new CopyOnWriteArrayList<TaskAttemptEvent>();
		var worker = ReactAgent.builder().name("worker").description("Worker agent")
				.model(new FixedResponseChatModel("worker result")).build();
		ChatModel parentModel = prompt -> {
			var answered = prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance);
			var reply = answered ? new AssistantMessage("parent result") : AssistantMessage.builder().toolCalls(List.of(
					new AssistantMessage.ToolCall("worker-call", "function", "worker", "{\"input\":\"delegate\"}"))).build();
			return new ChatResponse(List.of(new Generation(reply)));
		};
		var parent = ReactAgent.builder().name("parent").model(parentModel).tools(AgentTool.create(worker)).build();
		var config = CompileConfig.builder().withLifecycleListener(new GraphLifecycleListener() {
			@Override
			public void onTaskAttempt(TaskAttemptEvent event, RunnableConfig run) {
				if (event.phase() == TaskAttemptEvent.Phase.STARTED) {
					events.add(event);
				}
			}
		}).build();
		var graph = new StateGraph("orchestration", () -> Map.of("messages", new AppendStrategy()))
				.addNode("parent", parent.asNode(true, true)).addEdge(START, "parent").addEdge("parent", END).compile(config);
		var run = RunnableConfig.builder().addMetadata("_stream_", false).build();
		graph.stream(Map.of("messages", List.of(new UserMessage("delegate"))), run).blockLast(Duration.ofSeconds(5));

		var tool = events.stream().filter(event -> RunnableConfig.AGENT_TOOL_NAME.equals(event.nodeId()))
				.findFirst().orElseThrow();
		var model = events.stream().filter(event -> "worker".equals(event.agentName())
				&& RunnableConfig.AGENT_MODEL_NAME.equals(event.nodeId())).findFirst().orElseThrow();
		assertEquals(tool.taskId(), model.parentTaskId());
		assertEquals(List.of("orchestration", "parent", "parent", RunnableConfig.AGENT_TOOL_NAME, "worker",
				RunnableConfig.AGENT_MODEL_NAME), model.nodePath());
		assertEquals(1, model.attempt());
	}

	@Test
	void cancellingTheParentGraphCancelsTheChildAgentsTool() throws Exception {
		var childStarted = new CountDownLatch(1);
		var childCancelled = new CountDownLatch(1);
		var slowTool = new CancellableAsyncToolCallback() {
			@Override
			public String call(String args) {
				return call(args, new ToolContext(Map.of()));
			}

			@Override
			public ToolDefinition getToolDefinition() {
				return ToolDefinition.builder().name("slow").description("Wait for cancellation").inputSchema("{}").build();
			}

			@Override
			public CompletableFuture<String> callAsync(String args, ToolContext context, CancellationToken cancellation) {
				var result = new CompletableFuture<String>();
				cancellation.onCancel(() -> {
					childCancelled.countDown();
					result.cancel(true);
				});
				childStarted.countDown();
				return result;
			}
		};
		ChatModel childModel = prompt -> new ChatResponse(List.of(new Generation(
				AssistantMessage.builder().toolCalls(List.of(toolCall("slow-call", "slow"))).build())));
		ChatModel parentModel = prompt -> new ChatResponse(List.of(new Generation(AssistantMessage.builder()
				.toolCalls(List.of(new AssistantMessage.ToolCall("worker-call", "function", "worker", "{\"input\":\"wait\"}")))
				.build())));
		var worker = ReactAgent.builder().name("worker").description("A worker with a slow tool").model(childModel)
				.tools(slowTool).build();
		var parent = ReactAgent.builder().name("parent").model(parentModel).tools(AgentTool.create(worker)).build();
		var config = RunnableConfig.builder().threadId("cancel-child").addMetadata("_stream_", false).build();
		var error = new AtomicReference<Throwable>();
		var subscription = parent.getAndCompileGraph().stream(Map.of("messages", List.of(new UserMessage("delegate"))), config)
				.subscribe(ignored -> { }, error::set);
		try {
			assertTrue(childStarted.await(5, TimeUnit.SECONDS), () -> "Child tool did not start. Error " + error.get());
		}
		finally {
			subscription.dispose();
		}
		assertTrue(childCancelled.await(5, TimeUnit.SECONDS));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void directAgentToolsResumeByInterruptionIdWithoutRepeatingCompletedTools(boolean parallel, @TempDir Path directory)
			throws Exception {
		var childTools = new BoundaryTools();
		var parentTools = new BoundaryTools();
		var childStarts = new AtomicInteger();
		var childFinishes = new AtomicInteger();
		var parentCalls = new AtomicInteger();
		ChatModel childModel = prompt -> {
			var result = prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance);
			var reply = result ? new AssistantMessage("worker " + childFinishes.incrementAndGet())
					: AssistantMessage.builder().toolCalls(List.of(toolCall("review", "boundary_tool"))).build();
			if (!result) {
				childStarts.incrementAndGet();
			}
			return new ChatResponse(List.of(new Generation(reply)));
		};
		ChatModel parentModel = prompt -> {
			int call = parentCalls.incrementAndGet();
			var reply = call == 1 ? AssistantMessage.builder().toolCalls(List.of(
					new AssistantMessage.ToolCall("duplicate", "function", "worker", "{\"input\":\"left\"}"),
					toolCall("sibling", "boundary_tool"),
					new AssistantMessage.ToolCall("duplicate", "function", "worker", "{\"input\":\"right\"}"))).build()
					: new AssistantMessage("parent complete");
			return new ChatResponse(List.of(new Generation(reply)));
		};
		var run = RunnableConfig.builder().threadId("direct-agent-tool-pause").build();
		var parent = directAgentToolParent(directory, parallel, childModel, parentModel, childTools, parentTools);
		var first = assertInstanceOf(InterruptionMetadata.class, parent.invokeAndGetOutput("delegate", run).orElseThrow());
		assertEquals(2, first.pendingInterruptions().size());
		var left = first.pendingInterruptions().get(0);
		var right = first.pendingInterruptions().get(1);
		assertTrue(left.interruptionId().isPresent());
		assertTrue(right.interruptionId().isPresent());
		assertTrue(!left.interruptionId().equals(right.interruptionId()));
		assertEquals(2, childStarts.get());
		assertEquals(0, childTools.agentToolNodeExecutions.get());
		assertEquals(1, parentTools.agentToolNodeExecutions.get());
		assertEquals(1, parentCalls.get());

		parent = directAgentToolParent(directory, parallel, childModel, parentModel, childTools, parentTools);
		assertEquals(first.pendingInterruptions().stream().map(InterruptionMetadata::interruptionId).toList(),
				parent.getPendingInterruption(run).orElseThrow().pendingInterruptions().stream()
						.map(InterruptionMetadata::interruptionId).toList());
		var recovered = assertInstanceOf(InterruptionMetadata.class, parent.invokeAndGetOutput(Map.of(), run.withResume())
				.orElseThrow());
		assertEquals(first.pendingInterruptions().stream().map(InterruptionMetadata::interruptionId).toList(),
				recovered.pendingInterruptions().stream().map(InterruptionMetadata::interruptionId).toList());
		var afterFirst = assertInstanceOf(InterruptionMetadata.class, parent.invokeAndGetOutput(Map.of(),
				approve(run, right)).orElseThrow());
		assertEquals(left.interruptionId(), afterFirst.interruptionId());
		assertEquals(1, childFinishes.get());
		assertEquals(1, parentTools.agentToolNodeExecutions.get());
		assertEquals(1, parentCalls.get());

		parent = directAgentToolParent(directory, parallel, childModel, parentModel, childTools, parentTools);
		assertEquals(left.interruptionId(), parent.getPendingInterruption(run).orElseThrow().interruptionId());
		var result = parent.invokeAndGetOutput(Map.of(), approve(run, afterFirst)).orElseThrow();
		var messages = result.state().<List<?>>value("messages").orElseThrow();
		var reply = messages.stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
				.findFirst().orElseThrow();
		assertEquals(List.of("duplicate", "sibling", "duplicate"),
				reply.getResponses().stream().map(ToolResponseMessage.ToolResponse::id).toList());
		assertEquals("parent complete", assertInstanceOf(AssistantMessage.class, messages.get(messages.size() - 1)).getText());
		assertEquals(2, childStarts.get());
		assertEquals(2, childFinishes.get());
		assertEquals(2, childTools.agentToolNodeExecutions.get());
		assertEquals(1, parentTools.agentToolNodeExecutions.get());
		assertEquals(2, parentCalls.get());
		assertTrue(parent.getPendingInterruption(run).isEmpty());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void resumingAgentToolPreservesIdenticalResultsFromEarlierCalls(boolean parallel, @TempDir Path directory)
			throws Exception {
		var childTools = new BoundaryTools();
		var parentTools = new BoundaryTools();
		var childModel = new ScriptedToolModel(List.of(List.of(toolCall("review", "boundary_tool"))));
		var sibling = toolCall("sibling", "boundary_tool");
		var worker = new AssistantMessage.ToolCall("worker-call", "function", "worker", "{\"input\":\"review\"}");
		var parentModel = new ScriptedToolModel(List.of(List.of(sibling), List.of(worker, sibling)));
		var run = RunnableConfig.builder().threadId("repeated-sibling").build();
		var parent = directAgentToolParent(directory, parallel, childModel, parentModel, childTools, parentTools);
		var pause = assertInstanceOf(InterruptionMetadata.class, parent.invokeAndGetOutput("start", run).orElseThrow());
		assertEquals(2, parentTools.agentToolNodeExecutions.get());

		parent = directAgentToolParent(directory, parallel, childModel, parentModel, childTools, parentTools);
		var saved = parent.getCurrentState(run).state().<List<?>>value("messages").orElseThrow();
		var partial = assertInstanceOf(ToolResponseMessage.class, saved.get(4));
		assertEquals(toolResults(parentModel, 1), partial.getResults());
		var resumed = parent.invokeAndGetOutput(Map.of(), approve(run, pause)).orElseThrow();
		var history = resumed.state().<List<?>>value("messages").orElseThrow();
		var prompt = parentModel.prompts.get(2).getInstructions();
		assertEquals(5, prompt.size());
		assertEquals(prompt, history.subList(0, history.size() - 1));
		assertEquals(saved.subList(0, 4), prompt.subList(0, 4));
		assertEquals(List.of(worker, sibling), assertInstanceOf(AssistantMessage.class, prompt.get(3)).getToolCalls());
		var complete = assertInstanceOf(ToolResponseMessage.class, prompt.get(4));
		assertEquals(List.of("worker-call", "sibling"), complete.getResults().stream().map(ToolResultPart::id).toList());
		assertEquals(partial.getMetadata().get(MessageIdStrategy.MESSAGE_ID),
				complete.getMetadata().get(MessageIdStrategy.MESSAGE_ID));
		assertEquals(2, parentTools.agentToolNodeExecutions.get());
		assertEquals(1, childTools.agentToolNodeExecutions.get());
	}

	@Test
	void agentToolApprovalBypassesRetryAndErrorFormatting() throws Exception {
		var tools = new BoundaryTools();
		var childModel = new ScriptedToolModel(List.of(List.of(toolCall("review", "boundary_tool"))));
		var worker = ReactAgent.builder().name("worker").description("Worker requiring approval").model(childModel)
				.tools(ToolCallbacks.from(tools))
				.hooks(HumanInTheLoopHook.builder().approvalOn("boundary_tool", "Review").build())
				.saver(new MemorySaver()).build();
		var call = new AssistantMessage.ToolCall("worker-call", "function", "worker", "{\"input\":\"review\"}");
		var parentModel = new ScriptedToolModel(List.of(List.of(call)));
		var checks = new AtomicInteger();
		var formats = new AtomicInteger();
		var retry = ToolRetryInterceptor.builder().maxAttempts(3).initialDelay(0).retryOn(error -> {
			checks.incrementAndGet();
			return true;
		}).errorFormatter(error -> {
			formats.incrementAndGet();
			return "failed";
		}).build();
		var parent = ReactAgent.builder().name("parent").model(parentModel).tools(AgentTool.create(worker))
				.interceptors(retry).saver(new MemorySaver()).build();
		var run = RunnableConfig.builder().threadId("retry-approval").build();

		var pause = assertInstanceOf(InterruptionMetadata.class, parent.invokeAndGetOutput("start", run).orElseThrow());
		assertEquals(0, checks.get());
		assertEquals(0, formats.get());
		assertEquals(0, tools.agentToolNodeExecutions.get());

		parent.invokeAndGetOutput(Map.of(), approve(run, pause)).orElseThrow();
		assertEquals(1, tools.agentToolNodeExecutions.get());
		assertTrue(parent.getPendingInterruption(run).isEmpty());
	}

	@Test
	void resumingMixedReviewPreservesThePreviousHumanResponse() throws Exception {
		var tools = new BoundaryTools();
		var human = toolCall("human", "boundary_tool");
		var model = new ScriptedToolModel(List.of(List.of(human),
				List.of(toolCall("approved", "boundary_tool"), human)));
		var policy = ToolConfig.builder().allowedDecisions(FeedbackResult.RESPONDED, FeedbackResult.APPROVED).build();
		var approval = HumanInTheLoopHook.builder().approvalOn("boundary_tool", policy).build();
		var agent = ReactAgent.builder().name("review-history").model(model).tools(ToolCallbacks.from(tools))
				.hooks(approval).saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("review-history").build();
		var initial = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("start", config).orElseThrow());
		var answer = ToolFeedback.builder(initial.toolFeedbacks().get(0)).type("respond").response("done").build();
		var batch = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("", review(config, initial, answer)).orElseThrow());
		var calls = batch.toolFeedbacks();
		agent.invokeAndGetOutput("", review(config, batch,
				ToolFeedback.builder(calls.get(0)).result(FeedbackResult.APPROVED).build(),
				ToolFeedback.builder(calls.get(1)).type("respond").response("done").build())).orElseThrow();

		var messages = model.prompts.get(2).getInstructions();
		assertEquals(5, messages.size());
		assertEquals(toolResults(model, 1), assertInstanceOf(ToolResponseMessage.class, messages.get(2)).getResults());
		assertEquals(List.of("approved", "human"), toolResults(model, 2).stream().map(ToolResultPart::id).toList());
		assertEquals(1, tools.agentToolNodeExecutions.get());
	}

	private static RunnableConfig approve(RunnableConfig run, InterruptionMetadata interruption) {
		var feedback = InterruptionMetadata.builder(interruption).addToolFeedback(
				ToolFeedback.builder(interruption.toolFeedbacks().get(0)).result(FeedbackResult.APPROVED).build()).build();
		return RunnableConfig.builder(run).addHumanFeedback(feedback).build();
	}

	private static ReactAgent directAgentToolParent(Path directory, boolean parallel, ChatModel childModel,
			ChatModel parentModel, BoundaryTools childTools, BoundaryTools parentTools) {
		var saver = FileSystemSaver.builder().targetFolder(directory).build();
		var worker = ReactAgent.builder().name("worker").description("A worker that needs an approval").model(childModel)
				.tools(ToolCallbacks.from(childTools))
				.hooks(HumanInTheLoopHook.builder().approvalOn("boundary_tool", "Review").build())
				.saver(saver).build();
		return ReactAgent.builder().name("parent").model(parentModel)
				.tools(AgentTool.create(worker), ToolCallbacks.from(parentTools)[0])
				.parallelToolExecution(parallel).saver(saver).build();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void handoffKeepsTheActiveAgentAcrossTurnsAndSaverRestarts(boolean streaming, @TempDir Path directory) throws Exception {
		var salesCalls = new AtomicInteger();
		var supportCalls = new AtomicInteger();
		ChatModel sales = prompt -> {
			if (salesCalls.incrementAndGet() != 1) {
				throw new IllegalStateException("The sales model ran again after the handoff");
			}
			var handoff = new AssistantMessage.ToolCall("handoff-1", "function", "transfer_to_support", "{}");
			return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
					.toolCalls(List.of(handoff)).build())));
		};
		ChatModel support = prompt -> new ChatResponse(List.of(new Generation(
				new AssistantMessage("support reply " + supportCalls.incrementAndGet()))));
		var run = RunnableConfig.builder().threadId("handoff-thread").addMetadata("_stream_", streaming).build();
		var first = handoffGraph(directory, streamable(sales), streamable(support))
				.stream(Map.of("messages", List.of(new UserMessage("I need technical support"))), run)
				.blockLast(Duration.ofSeconds(5)).state();
		assertEquals("support", first.value("activeAgent").orElseThrow());
		assertEquals(1, salesCalls.get());
		assertEquals(1, supportCalls.get());

		var secondEvents = handoffGraph(directory, streamable(sales), streamable(support))
				.stream(Map.of("messages", List.of(new UserMessage("The issue happened again"))), run)
				.collectList().block(Duration.ofSeconds(5));
		var second = secondEvents.get(secondEvents.size() - 1).state();
		assertEquals(1, salesCalls.get());
		assertEquals(2, supportCalls.get());
		var messages = second.<List<?>>value("messages").orElseThrow();
		var response = messages.stream().filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast).flatMap(tool -> tool.getResponses().stream()).toList();
		assertEquals(List.of("handoff-1"), response.stream().map(ToolResponseMessage.ToolResponse::id).toList());
		assertEquals("support reply 2", assertInstanceOf(AssistantMessage.class, messages.get(messages.size() - 1)).getText());
		if (streaming) {
			assertEquals(List.of("support reply 2"), secondEvents.stream().filter(StreamingOutput.class::isInstance)
					.map(StreamingOutput.class::cast).filter(out -> out.getOutputType() == OutputType.AGENT_MODEL_STREAMING)
					.map(out -> out.message().getText()).toList());
		}
	}

	private static ChatModel streamable(ChatModel model) {
		return new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				return model.call(prompt);
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.defer(() -> Flux.just(call(prompt)));
			}
		};
	}

	private static CompiledGraph handoffGraph(Path directory, ChatModel sales, ChatModel support) throws Exception {
		var saver = FileSystemSaver.builder().targetFolder(directory).build();
		var salesAgent = ReactAgent.builder().name("sales").model(sales)
				.tools(ToolCallbacks.from(new TransferTool())).saver(saver).build();
		var supportAgent = ReactAgent.builder().name("support").model(support).saver(saver).build();
		var compile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
				.taskCheckpoints(true).build();
		return new StateGraph(() -> Map.of("messages", new AppendStrategy(false)))
				.addNode("sales", salesAgent.asNode(true, true))
				.addNode("support", supportAgent.asNode(true, true))
				.addConditionalEdges(START, AsyncCommandAction.node_async((state, config) ->
						new Command(state.<String>value("activeAgent").orElse("sales"))),
						Map.of("sales", "sales", "support", "support"))
				.addConditionalEdges("sales", AsyncCommandAction.node_async((state, config) ->
						new Command(state.<String>value("activeAgent").orElse(END))),
						Map.of("support", "support", END, END))
				.addEdge("support", END).compile(compile);
	}

	static class TransferTool {

		@Tool(name = "transfer_to_support", description = "Transfer to support", returnDirect = true)
		public String transfer(ToolContext context) {
			ToolContextHelper.getStateForUpdate(context).orElseThrow().put("activeAgent", "support");
			return "Transferred to support";
		}

	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void supervisorResumesOnlyTheWorkerAwaitingToolApproval(boolean streaming, @TempDir Path directory) throws Exception {
		var tools = new BoundaryTools();
		var leftCalls = new AtomicInteger();
		var rightCalls = new AtomicInteger();
		var model = new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				var user = prompt.getInstructions().stream().filter(UserMessage.class::isInstance)
						.map(UserMessage.class::cast).findFirst().orElseThrow();
				if ("left".equals(user.getText())) {
					leftCalls.incrementAndGet();
					return new ChatResponse(List.of(new Generation(new AssistantMessage("left complete"))));
				}
				rightCalls.incrementAndGet();
				boolean hasToolResult = prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance);
				var reply = hasToolResult ? new AssistantMessage("right complete")
						: AssistantMessage.builder().toolCalls(List.of(toolCall("approval-call", "boundary_tool"))).build();
				return new ChatResponse(List.of(new Generation(reply)));
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.just(call(prompt));
			}
		};
		var config = RunnableConfig.builder().threadId("supervisor").addMetadata("_stream_", streaming).build();
		var beforeRestart = supervisor(directory, model, tools);
		var pause = assertInstanceOf(InterruptionMetadata.class,
				beforeRestart.stream(Map.of(), config).blockLast(Duration.ofSeconds(5)));
		assertTrue(pause.interruptionId().isPresent());
		assertEquals(1, leftCalls.get());
		assertEquals(1, rightCalls.get());
		assertEquals(0, tools.agentToolNodeExecutions.get());

		var feedback = InterruptionMetadata.builder(pause).addToolFeedback(
				ToolFeedback.builder(pause.toolFeedbacks().get(0)).result(FeedbackResult.APPROVED).build()).build();
		var resumedConfig = RunnableConfig.builder(config).addHumanFeedback(feedback).build();
		var afterRestart = supervisor(directory, model, tools);
		var result = afterRestart.stream(Map.of(), resumedConfig).blockLast(Duration.ofSeconds(5)).state();
		var messages = result.<List<Object>>value("messages").orElseThrow();
		assertEquals(List.of("left complete", "right complete"), messages.stream()
				.filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
				.filter(message -> !message.hasToolCalls()).map(AssistantMessage::getText).toList());
		var request = messages.stream().filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
				.filter(AssistantMessage::hasToolCalls).findFirst().orElseThrow();
		var response = messages.stream().filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
		assertEquals(request.getToolCalls().get(0).id(), response.getResults().get(0).id());
		assertEquals(1, leftCalls.get());
		assertEquals(2, rightCalls.get());
		assertEquals(1, tools.agentToolNodeExecutions.get());
	}

	private static CompiledGraph supervisor(Path directory, ChatModel model, BoundaryTools tools) throws Exception {
		var saver = FileSystemSaver.builder().targetFolder(directory).build();
		var worker = ReactAgent.builder().name("worker").model(model).tools(ToolCallbacks.from(tools))
				.hooks(HumanInTheLoopHook.builder().approvalOn("boundary_tool", "Review the worker's call").build())
				.saver(saver).build();
		var compile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
				.taskCheckpoints(true).build();
		return new StateGraph(() -> Map.of("messages", new AppendStrategy()))
				.addNode("supervisor", AsyncMultiCommandAction.node_async((state, config) ->
						MultiCommand.dispatch(List.of(new Send("worker", Map.of("messages", List.of(new UserMessage("left")))),
								new Send("worker", Map.of("messages", List.of(new UserMessage("right"))))), Map.of())),
						Map.of("worker", "worker"))
				.addNode("worker", worker.asNode(true, true))
				.addEdge(START, "supervisor").addEdge("worker", END).compile(compile);
	}

	@Test
	void toolCallsShouldBeExecutedByAgentToolNodeNotChatClientAutoAdvisor() throws Exception {
		ToolCallThenFinalChatModel chatModel = new ToolCallThenFinalChatModel();
		BoundaryTools tools = new BoundaryTools();
		ToolCallback toolCallback = ToolCallbacks.from(tools)[0];

		var client = ChatClient.builder(chatModel).defaultAdvisors(ToolCallingAdvisor.builder().build()).build();
		ReactAgent agent = ReactAgent.builder()
				.name("tool-boundary-agent")
				.chatClient(client)
				.tools(toolCallback)
				.saver(new MemorySaver())
				.build();

		AssistantMessage result = agent.call("call the boundary tool",
				RunnableConfig.builder().threadId("tool-boundary-thread").addMetadata("_stream_", false).build());

		assertEquals("final response", result.getText());
		assertEquals(2, chatModel.callCount.get());
		assertEquals(1, tools.agentToolNodeExecutions.get());
		assertEquals(0, tools.chatClientAdvisorExecutions.get());
	}

	@Test
	void toolOnlyAgentShouldNotReplaceProviderOptionsWithGenericToolOptions() throws Exception {
		AtomicReference<ModelRequest> capturedRequest = new AtomicReference<>();
		ToolCallback toolCallback = ToolCallbacks.from(new BoundaryTools())[0];
		ReactAgent agent = ReactAgent.builder()
				.name("provider-options-agent")
				.model(new FixedResponseChatModel("provider response"))
				.tools(toolCallback)
				.interceptors(new CapturingModelInterceptor(capturedRequest))
				.saver(new MemorySaver())
				.build();

		AssistantMessage result = agent.call("use available tools if needed",
				RunnableConfig.builder().threadId("provider-options-thread").addMetadata("_stream_", false).build());

		assertEquals("provider response", result.getText());
		assertNull(capturedRequest.get().getOptions());
	}

	@Test
	void resumesWithRejectedAndEditedCallsInTheSameBatch() throws Exception {
		var tools = new BoundaryTools();
		var chatModel = new BatchToolChatModel();
		var approval = HumanInTheLoopHook.builder().approvalOn("boundary_tool", "Review this tool").build();
		var agent = ReactAgent.builder().name("approval-batch").model(chatModel)
				.tools(ToolCallbacks.from(tools)).hooks(List.of(approval)).toolCallLimits(1, 1)
				.saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("approval-batch").addMetadata("_stream_", false).build();

		var interrupted = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("review this batch", config).orElseThrow());
		assertEquals(2, interrupted.toolFeedbacks().size());
		assertEquals(0, tools.agentToolNodeExecutions.get());

		var decisions = InterruptionMetadata.builder(interrupted)
				.toolFeedbacks(List.of(
						ToolFeedback.builder(interrupted.toolFeedbacks().get(0))
								.result(FeedbackResult.REJECTED).description("denied").build(),
						ToolFeedback.builder(interrupted.toolFeedbacks().get(1))
								.result(FeedbackResult.EDITED).arguments("{\"edited\":true}").build()))
				.build();
		var resumed = RunnableConfig.builder().threadId("approval-batch").addMetadata("_stream_", false)
				.addHumanFeedback(decisions).build();
		agent.invokeAndGetOutput("", resumed).orElseThrow();
		assertEquals(1, tools.agentToolNodeExecutions.get());

		var assistant = chatModel.followup.get().getInstructions().stream()
				.filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast).findFirst().orElseThrow();
		assertEquals(List.of("{}", "{\"edited\":true}"),
				assistant.getToolCalls().stream().map(AssistantMessage.ToolCall::arguments).toList());
		assertEquals(List.of(ReasoningPart.of("reasoning")), assistant.getReasoning());
		assertEquals(BatchToolChatModel.SIGNATURE, ((ToolCallPart) assistant.getParts().get(2)).payload());
		var toolMessage = chatModel.followup.get().getInstructions().stream()
				.filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
		assertEquals(List.of("first", "second"), toolMessage.getResults().stream().map(ToolResultPart::id).toList());
		assertEquals(List.of(true, false), toolMessage.getResults().stream().map(ToolResultPart::isError).toList());
	}

	@Test
	void rejectsTheWholeOverBudgetBatchBeforeExecutingAnyTool() throws Exception {
		var tools = new BoundaryTools();
		var hook = ToolCallLimitHook.builder().runLimit(1).build();
		var agent = ReactAgent.builder().name("limit-batch").model(new BatchToolChatModel())
				.tools(ToolCallbacks.from(tools)).hooks(List.of(hook)).saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("limit-batch").addMetadata("_stream_", false).build();
		assertTrue(agent.call("request two calls", config).getText().contains("run limit (2/1)"));
		assertEquals(0, tools.agentToolNodeExecutions.get());
	}

	@Test
	void restoresConditionalReviewAndReturnsTheHumanResponseWithoutRunningTheReviewedCall(@TempDir Path directory)
			throws Exception {
		var tools = new BoundaryTools();
		var model = new ScriptedToolModel(List.of(List.of(toolCall("automatic", "boundary_tool"),
				new AssistantMessage.ToolCall("question", "function", "boundary_tool", "{\"question\":\"Which option?\"}"))));
		var evaluations = new AtomicInteger();
		var initialPolicy = ToolConfig.builder().allowedDecisions(FeedbackResult.RESPONDED).when(request -> {
			evaluations.incrementAndGet();
			return request.getArguments().contains("question");
		}).build();
		var config = RunnableConfig.builder().threadId("conditional-review").build();
		var initial = approvalAgent(directory, model, tools, initialPolicy);

		var pause = assertInstanceOf(InterruptionMetadata.class, initial.invokeAndGetOutput("choose", config).orElseThrow());
		var action = pause.toolFeedbacks().get(0);
		assertEquals(1, pause.toolFeedbacks().size());
		assertEquals("question", action.getId());
		assertEquals(List.of(FeedbackResult.RESPONDED), action.getAllowedDecisions());
		assertEquals(List.of("automatic"), pause.getToolsAutomaticallyApproved().stream()
				.map(AssistantMessage.ToolCall::id).toList());
		assertEquals(0, tools.agentToolNodeExecutions.get());

		var changedPolicy = ToolConfig.builder().when(request -> {
			throw new AssertionError("A pending review must use its checkpointed policy");
		}).build();
		var restored = approvalAgent(directory, model, tools, changedPolicy);
		var readback = assertInstanceOf(InterruptionMetadata.class,
				restored.invokeAndGetOutput("", config.withResume()).orElseThrow());
		assertEquals(pause.interruptionId(), readback.interruptionId());
		assertEquals(List.of(FeedbackResult.RESPONDED), readback.toolFeedbacks().get(0).getAllowedDecisions());
		assertThrows(IllegalArgumentException.class, () -> restored.invokeAndGetOutput("",
				review(config, pause, ToolFeedback.builder(action).result(FeedbackResult.APPROVED).build())));
		assertThrows(IllegalArgumentException.class, () -> restored.invokeAndGetOutput("",
				review(config, pause, ToolFeedback.builder(action).result(FeedbackResult.RESPONDED).build())));
		assertEquals(0, tools.agentToolNodeExecutions.get());

		restored.invokeAndGetOutput("", review(config, pause,
				ToolFeedback.builder(action).type("respond").response("Option B").build())).orElseThrow();
		assertEquals(2, evaluations.get());
		assertEquals(1, tools.agentToolNodeExecutions.get());
		var results = toolResults(model, 1);
		assertEquals(List.of("automatic", "question"), results.stream().map(ToolResultPart::id).toList());
		assertFalse(results.get(1).isError());
		assertEquals("Option B", results.get(1).toToolResponse().responseData());
	}

	@Test
	void validatesTheEntireReviewBeforeRunningAnyToolAndRejectsStaleBatchIds() throws Exception {
		var tools = new BoundaryTools();
		var batch = List.of(toolCall("first", "boundary_tool"), toolCall("second", "boundary_tool"));
		var model = new ScriptedToolModel(List.of(batch, batch));
		var agent = ReactAgent.builder().name("review-validation").model(model).tools(ToolCallbacks.from(tools))
				.hooks(HumanInTheLoopHook.builder().approvalOn("boundary_tool", "Review").build())
				.saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("review-validation").build();
		var pause = assertInstanceOf(InterruptionMetadata.class, agent.invokeAndGetOutput("review batch", config).orElseThrow());
		var first = ToolFeedback.builder(pause.toolFeedbacks().get(0)).type("approve").build();
		var second = ToolFeedback.builder(pause.toolFeedbacks().get(1)).type("approve").build();
		var partial = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("", review(config, pause, first)).orElseThrow());
		assertEquals(pause.interruptionId(), partial.interruptionId());
		assertEquals(List.of("first", "second"), partial.toolFeedbacks().stream().map(ToolFeedback::getId).toList());
		assertThrows(IllegalArgumentException.class,
				() -> agent.invokeAndGetOutput("", review(config, pause, first, first, second)));
		assertThrows(IllegalArgumentException.class, () -> agent.invokeAndGetOutput("", review(config, pause, first,
				ToolFeedback.builder(second).id("other").build())));
		for (String arguments : List.of("", "{", "{} {}")) {
			var invalidEdit = ToolFeedback.builder(second).type("edit").arguments(arguments).build();
			assertThrows(IllegalArgumentException.class,
					() -> agent.invokeAndGetOutput("", review(config, pause, first, invalidEdit)));
		}
		assertEquals(0, tools.agentToolNodeExecutions.get());

		var next = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("", review(config, pause, second, first)).orElseThrow());
		assertFalse(pause.interruptionId().equals(next.interruptionId()));
		assertEquals(2, tools.agentToolNodeExecutions.get());
		assertThrows(IllegalArgumentException.class,
				() -> agent.invokeAndGetOutput("", review(config, pause, first, second)));
		assertEquals(2, tools.agentToolNodeExecutions.get());
		agent.invokeAndGetOutput("", review(config, next, first, second)).orElseThrow();
		assertEquals(4, tools.agentToolNodeExecutions.get());
	}

	@Test
	void restoresApprovedArgumentsFromACheckpointBeforeToolDispatch(@TempDir Path directory) throws Exception {
		var tools = new ConfirmationTools();
		var model = new ScriptedToolModel(List.of(List.of(toolCall("call", "boundary_tool"))));
		var config = RunnableConfig.builder().threadId("approval-dispatch").build();
		var first = approvalDispatchAgent(directory, model, tools);
		var pause = assertInstanceOf(InterruptionMetadata.class, first.invokeAndGetOutput("run tool", config).orElseThrow());
		var edited = ToolFeedback.builder(pause.toolFeedbacks().get(0)).type("edit").arguments("{\"edited\":true}").build();
		var beforeTool = assertInstanceOf(InterruptionMetadata.class,
				first.invokeAndGetOutput("", review(config, pause, edited)).orElseThrow());
		assertTrue(beforeTool.toolFeedbacks().isEmpty());
		assertEquals(0, tools.executions.get());

		approvalDispatchAgent(directory, model, tools).invokeAndGetOutput("", config.withResume()).orElseThrow();
		assertEquals(1, tools.executions.get());
		assertFalse(toolResults(model, 1).get(0).isError());
	}

	private static ReactAgent approvalDispatchAgent(Path directory, ChatModel model, ConfirmationTools tools) {
		var saver = FileSystemSaver.builder().targetFolder(directory).build();
		var compileConfig = CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
				.interruptsBefore(List.of(RunnableConfig.AGENT_TOOL_NAME)).build();
		return ReactAgent.builder().name("approval-dispatch").model(model).tools(ToolCallbacks.from(tools))
				.compileConfig(compileConfig).build();
	}

	@Test
	void rejectsAnInterceptorRewriteThatWouldRequireReview() throws Exception {
		var tools = new BoundaryTools();
		var model = new ScriptedToolModel(List.of(List.of(toolCall("call", "boundary_tool"))));
		var interceptor = new ToolInterceptor() {
			@Override
			public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
				return handler.call(ToolCallRequest.builder(request).arguments("{\"requiresReview\":true}").build());
			}

			@Override
			public String getName() {
				return "rewrite-arguments";
			}
		};
		var policy = ToolConfig.builder().when(request -> request.getArguments().contains("requiresReview")).build();
		var agent = ReactAgent.builder().name("rewrite-review").model(model).tools(ToolCallbacks.from(tools))
				.hooks(HumanInTheLoopHook.builder().approvalOn("boundary_tool", policy).build())
				.interceptors(interceptor).saver(new MemorySaver()).build();
		agent.invokeAndGetOutput("run ordinary call", RunnableConfig.builder().threadId("rewrite-review").build()).orElseThrow();

		assertEquals(0, tools.agentToolNodeExecutions.get());
		assertTrue(toolResults(model, 1).get(0).isError());
	}

	private static ReactAgent approvalAgent(Path directory, ChatModel model, BoundaryTools tools, ToolConfig policy) {
		return ReactAgent.builder().name("conditional-review").model(model).tools(ToolCallbacks.from(tools))
				.hooks(HumanInTheLoopHook.builder().approvalOn("boundary_tool", policy).build())
				.saver(FileSystemSaver.builder().targetFolder(directory).build()).build();
	}

	private static RunnableConfig review(RunnableConfig config, InterruptionMetadata request, ToolFeedback... decisions) {
		return RunnableConfig.builder(config).addHumanFeedback(InterruptionMetadata.builder(request)
				.toolFeedbacks(List.of(decisions)).build()).build();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void reportsAnOverBudgetBatchWithErrorBehavior(boolean resume) throws Exception {
		var tools = new BoundaryTools();
		var model = new BatchToolChatModel();
		var hook = ToolCallLimitHook.builder().threadLimit(1)
				.exitBehavior(ToolCallLimitHook.ExitBehavior.ERROR).build();
		var agent = ReactAgent.builder().name("limit-error").model(model)
				.tools(ToolCallbacks.from(tools)).hooks(List.of(hook)).saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("limit-error").addMetadata("_stream_", false).build();
		assertThrows(ToolCallLimitExceededException.class, () -> agent.call("request two calls", config));
		assertEquals(0, tools.agentToolNodeExecutions.get());

		if (resume) {
			agent.invokeAndGetOutput("", config.withResume()).orElseThrow();
		}
		else {
			agent.call("next", RunnableConfig.builder().threadId("limit-error").addMetadata("_stream_", false).build());
		}
		var messages = model.followup.get().getInstructions();
		assertEquals(resume ? 3 : 4, messages.size());
		if (!resume) {
			assertEquals("next", assertInstanceOf(UserMessage.class, messages.get(3)).getText());
		}
		assertInstanceOf(AssistantMessage.class, messages.get(1));
		var results = assertInstanceOf(ToolResponseMessage.class, messages.get(2)).getResults();
		assertEquals(List.of("first", "second"), results.stream().map(ToolResultPart::id).toList());
		assertTrue(results.stream().allMatch(ToolResultPart::isError));
		assertEquals(0, tools.agentToolNodeExecutions.get());
	}

	@Test
	void preservesHumanResponsesWhenTheRemainingCallsExceedTheRunLimit(@TempDir Path directory) throws Exception {
		var tools = new BoundaryTools();
		var human = toolCall("human", "boundary_tool");
		var model = new ScriptedToolModel(List.of(List.of(human),
				List.of(toolCall("first", "boundary_tool"), human, toolCall("last", "boundary_tool"))));
		var policy = ToolConfig.builder().allowedDecisions(FeedbackResult.RESPONDED, FeedbackResult.APPROVED).build();
		var approval = HumanInTheLoopHook.builder().approvalOn("boundary_tool", policy).build();
		var limit = ToolCallLimitHook.builder().runLimit(1).exitBehavior(ToolCallLimitHook.ExitBehavior.ERROR).build();
		var agent = ReactAgent.builder().name("review-limit").model(model).tools(ToolCallbacks.from(tools))
				.hooks(List.of(approval, limit)).saver(FileSystemSaver.builder().targetFolder(directory).build()).build();
		var config = RunnableConfig.builder().threadId("review-limit").addMetadata("_stream_", false).build();

		var initial = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("start", config).orElseThrow());
		var answer = ToolFeedback.builder(initial.toolFeedbacks().get(0)).type("respond").response("done").build();
		var batch = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("", review(config, initial, answer)).orElseThrow());
		var calls = batch.toolFeedbacks();
		var decisions = review(config, batch,
				ToolFeedback.builder(calls.get(0)).result(FeedbackResult.APPROVED).build(),
				ToolFeedback.builder(calls.get(1)).type("respond").response("done").build(),
				ToolFeedback.builder(calls.get(2)).result(FeedbackResult.APPROVED).build());
		assertThrows(ToolCallLimitExceededException.class, () -> agent.invokeAndGetOutput("", decisions));

		agent.call("next", config);
		var messages = model.prompts.get(2).getInstructions();
		assertEquals(6, messages.size());
		assertEquals(toolResults(model, 1), assertInstanceOf(ToolResponseMessage.class, messages.get(2)).getResults());
		var results = assertInstanceOf(ToolResponseMessage.class, messages.get(4)).getResults();
		assertEquals(List.of("first", "human", "last"), results.stream().map(ToolResultPart::id).toList());
		assertEquals(List.of(true, false, true), results.stream().map(ToolResultPart::isError).toList());
		assertEquals("done", results.get(1).toToolResponse().responseData());
		assertEquals(0, tools.agentToolNodeExecutions.get());
	}

	@Test
	void toolMetadataRequiresConfirmationWithoutAnExplicitHook() throws Exception {
		var tools = new ConfirmationTools();
		var agent = ReactAgent.builder().name("metadata-approval").model(new BatchToolChatModel())
				.tools(ToolCallbacks.from(tools)).saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("metadata-approval").addMetadata("_stream_", false).build();

		var interruption = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("request a review", config).orElseThrow());
		assertEquals(0, tools.executions.get());
		var decisions = InterruptionMetadata.builder(interruption).toolFeedbacks(interruption.toolFeedbacks().stream()
				.map(decision -> ToolFeedback.builder(decision).result(FeedbackResult.APPROVED).build()).toList()).build();
		agent.invokeAndGetOutput("", RunnableConfig.builder(config).addHumanFeedback(decisions).build()).orElseThrow();
		assertEquals(2, tools.executions.get());
	}

	@Test
	void synthesizesFinalAnswerAfterUsingTheLastAllowedToolCall() throws Exception {
		var tools = new BoundaryTools();
		var hook = ToolCallLimitHook.builder().runLimit(1).threadLimit(1)
				.exitBehavior(ToolCallLimitHook.ExitBehavior.ERROR).build();
		var agent = ReactAgent.builder().name("limit-final").model(new ToolCallThenFinalChatModel())
				.tools(ToolCallbacks.from(tools)).hooks(List.of(hook)).saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("limit-final").addMetadata("_stream_", false).build();

		assertEquals("final response", agent.call("use the tool", config).getText());
		assertEquals(1, tools.agentToolNodeExecutions.get());
	}

	@Test
	void resetsTheRunLimitForANewTurnWithTheSameConfig() throws Exception {
		var tools = new BoundaryTools();
		var hook = ToolCallLimitHook.builder().runLimit(2).build();
		var agent = ReactAgent.builder().name("run-reset").model(alwaysTwoToolCalls())
				.tools(ToolCallbacks.from(tools)).hooks(List.of(hook)).saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("run-reset").addMetadata("_stream_", false).build();

		assertTrue(agent.call("first batch", config).getText().contains("run limit (4/2)"));
		assertEquals(2, tools.agentToolNodeExecutions.get());
		assertTrue(agent.call("second batch", config).getText().contains("run limit (4/2)"));
		assertEquals(4, tools.agentToolNodeExecutions.get());
	}

	@Test
	void preservesTheThreadLimitWithAFreshConfigOnTheSameCheckpointThread() throws Exception {
		var tools = new BoundaryTools();
		var hook = ToolCallLimitHook.builder().threadLimit(3).build();
		var agent = ReactAgent.builder().name("thread-budget").model(alwaysTwoToolCalls())
				.tools(ToolCallbacks.from(tools)).hooks(List.of(hook)).saver(new MemorySaver()).build();

		var firstConfig = RunnableConfig.builder().threadId("thread-budget").addMetadata("_stream_", false).build();
		assertTrue(agent.call("first batch", firstConfig).getText().contains("thread limit (4/3)"));
		assertEquals(2, tools.agentToolNodeExecutions.get());

		var freshConfig = RunnableConfig.builder().threadId("thread-budget").addMetadata("_stream_", false).build();
		assertTrue(agent.call("second batch", freshConfig).getText().contains("thread limit (4/3)"));
		assertEquals(2, tools.agentToolNodeExecutions.get());
	}

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = "duplicate")
	void separatesApprovalForMissingOrRepeatedCallIds(String providerId) throws Exception {
		var tools = new ConfirmationTools();
		var model = new BatchToolChatModel(providerId, providerId);
		var agent = ReactAgent.builder().name("positional-approval").model(model).tools(ToolCallbacks.from(tools))
				.saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("positional-approval").addMetadata("_stream_", false).build();

		var interruption = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("review both calls", config).orElseThrow());
		var pending = interruption.toolFeedbacks();
		assertEquals(List.of("#0", "#1"), pending.stream().map(ToolFeedback::getId).toList());
		var decisions = InterruptionMetadata.builder(interruption).toolFeedbacks(List.of(
				ToolFeedback.builder(pending.get(0)).result(FeedbackResult.APPROVED).build(),
				ToolFeedback.builder(pending.get(1)).result(FeedbackResult.REJECTED).description("denied").build())).build();
		agent.invokeAndGetOutput("", RunnableConfig.builder(config).addHumanFeedback(decisions).build()).orElseThrow();

		assertEquals(1, tools.executions.get());
		var result = model.followup.get().getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
		assertEquals(List.of(false, true), result.getResults().stream().map(ToolResultPart::isError).toList());
		result.getResults().forEach(part -> assertEquals(providerId, part.id()));
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void exposesTheFinishReasonAndSkipsToolsInFilteredResponses(boolean stream) throws Exception {
		var tools = new ConfirmationTools();
		var model = new ChatModel() {

			@Override
			public ChatResponse call(Prompt prompt) {
				var call = new AssistantMessage.ToolCall("blocked", "function", "boundary_tool", "{}");
				var message = AssistantMessage.builder().content("filtered").toolCalls(List.of(call)).build();
				var metadata = ChatGenerationMetadata.builder().finishReason("provider_refusal")
						.finishReasonCategory(FinishReasonCategory.FILTERED).build();
				return new ChatResponse(List.of(new Generation(message, metadata)));
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.just(call(prompt));
			}

		};
		var agent = ReactAgent.builder().name("filtered-agent").model(model).tools(ToolCallbacks.from(tools))
				.saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("filtered-agent").addMetadata("_stream_", stream).build();

		var answer = agent.call("run the tool", config);
		assertEquals("filtered", answer.getText());
		assertEquals("provider_refusal", answer.getMetadata().get(FinishReasonMetadata.FINISH_REASON));
		assertEquals("FILTERED", answer.getMetadata().get(FinishReasonMetadata.CATEGORY));
		assertEquals(0, tools.executions.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void blocksToolsOutsideTheOutgoingSelection(boolean stream) throws Exception {
		for (List<String> selection : List.of(List.of("allowed"), List.<String>of())) {
			var tools = new ScopedTools();
			var callbacks = List.of(ToolCallbacks.from(tools));
			var excluded = callbacks.stream().filter(tool -> tool.getToolDefinition().name().equals("excluded"))
					.findFirst().orElseThrow();
			var model = new ScriptedToolModel(List.of(List.of(toolCall("1", "excluded"))));
			var agent = ReactAgent.builder().name("request-tool-scope").model(model).tools(callbacks)
					.resolver(name -> excluded)
					.interceptors(new ModelInterceptor() {
						@Override
						public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
							return handler.call(ModelRequest.builder(request).tools(selection).build());
						}

						@Override
						public String getName() {
							return "select-tools";
						}
					}).build();

			runAgent(agent, stream);
			assertEquals(selection, promptToolNames(model, 0));
			assertEquals(0, tools.excludedCalls.get());
			assertTrue(toolResults(model, 1).get(0).isError());
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void checksToolsAfterTheLastChatClientAdvisor(boolean stream) throws Exception {
		var tools = new ScopedTools();
		var callbacks = List.of(ToolCallbacks.from(tools));
		var local = callbacks.stream().filter(tool -> tool.getToolDefinition().name().equals("excluded"))
				.findFirst().orElseThrow();
		var clientTool = callbacks.stream().filter(tool -> tool.getToolDefinition().name().equals("allowed"))
				.findFirst().orElseThrow();
		var model = new ScriptedToolModel(List.of(List.of(toolCall("1", "excluded"), toolCall("2", "allowed"))));
		var client = ChatClient.builder(model).defaultTools(clientTool).defaultAdvisors(new BaseAdvisor() {
			@Override
			public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
				var options = (ToolCallingChatOptions) request.prompt().getOptions();
				assertEquals(List.of("allowed", "excluded"), options.getToolCallbacks().stream()
						.map(tool -> tool.getToolDefinition().name()).sorted().toList());
				return new ChatClientRequest(new Prompt(request.prompt().getInstructions(),
						options.mutate().toolCallbacks(List.of(clientTool)).build()), request.context());
			}

			@Override
			public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
				return response;
			}

			@Override
			public int getOrder() {
				return Ordered.LOWEST_PRECEDENCE - 1;
			}

			@Override
			public String getName() {
				return "remove-tool-before-model";
			}
		}).build();
		var agent = ReactAgent.builder().name("advisor-tool-scope").chatClient(client).tools(local).build();

		runAgent(agent, stream);
		assertEquals(List.of("allowed"), promptToolNames(model, 0));
		assertEquals(0, tools.excludedCalls.get());
		assertEquals(1, tools.allowedCalls.get());
		assertEquals(List.of(true, false), toolResults(model, 1).stream().map(ToolResultPart::isError).toList());
	}

	@Test
	void appliesTheSameScopeToToolCallsCarriedInStreamMetadata() throws Exception {
		var tools = new ScopedTools();
		var model = new ScriptedToolModel(List.of(List.of(toolCall("1", "excluded")))) {
			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				var response = call(prompt);
				var calls = response.getResult().getOutput().getToolCalls();
				if (calls.isEmpty()) {
					return Flux.just(response);
				}
				return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("")))),
						new ChatResponse(List.of(), ChatResponseMetadata.builder().keyValue("toolCalls", calls).build()));
			}
		};
		var allowed = List.of(ToolCallbacks.from(tools)).stream()
				.filter(tool -> tool.getToolDefinition().name().equals("allowed")).findFirst().orElseThrow();
		var agent = ReactAgent.builder().name("metadata-tool-scope").model(model).tools(allowed)
				.resolver(name -> List.of(ToolCallbacks.from(tools)).stream()
						.filter(tool -> tool.getToolDefinition().name().equals(name)).findFirst().orElse(null))
				.build();

		runAgent(agent, true);
		assertEquals(0, tools.excludedCalls.get());
		assertTrue(toolResults(model, 1).get(0).isError());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void appliesDefaultPerToolLimitInSequentialAndParallelBatches(boolean parallel) throws Exception {
		var tools = new ScopedTools();
		var calls = IntStream.rangeClosed(1, 41).mapToObj(i -> toolCall("call-" + i, "allowed")).toList();
		var model = new ScriptedToolModel(List.of(calls));
		var agent = ReactAgent.builder().name("default-tool-budget").model(model).tools(ToolCallbacks.from(tools))
				.parallelToolExecution(parallel).build();

		runAgent(agent, false);
		assertEquals(40, tools.allowedCalls.get());
		assertEquals(1, toolResults(model, 1).stream().filter(ToolResultPart::isError).count());
	}

	@Test
	void carriesTheTurnBudgetThroughApprovalOnAFreshConfig() throws Exception {
		var tools = new ScopedTools();
		var approval = new ConfirmationTools();
		var model = new ScriptedToolModel(List.of(List.of(toolCall("first", "allowed")),
				List.of(toolCall("second", "boundary_tool"))));
		var agent = ReactAgent.builder().name("approval-budget").model(model)
				.tools(ToolCallbacks.from(tools)).tools(ToolCallbacks.from(approval)).toolCallLimits(1, 1)
				.saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("approval-budget").addMetadata("_stream_", false).build();
		var interruption = assertInstanceOf(InterruptionMetadata.class,
				agent.invokeAndGetOutput("call two tools", config).orElseThrow());
		var decisions = InterruptionMetadata.builder(interruption)
				.toolFeedbacks(List.of(ToolFeedback.builder(interruption.toolFeedbacks().get(0))
						.result(FeedbackResult.APPROVED).build()))
				.build();
		var resumed = RunnableConfig.builder().threadId("approval-budget").addMetadata("_stream_", false)
				.addHumanFeedback(decisions).build();

		agent.invokeAndGetOutput("", resumed).orElseThrow();
		assertEquals(1, tools.allowedCalls.get());
		assertEquals(0, approval.executions.get());
		assertTrue(toolResults(model, 2).get(0).isError());
		assertTrue(toolResults(model, 2).get(0).toToolResponse().responseData().contains("Total tool call limit (1)"));
	}

	private static void runAgent(ReactAgent agent, boolean stream) throws Exception {
		if (stream) {
			agent.stream("exercise the tool boundary", RunnableConfig.builder().build())
					.blockLast(Duration.ofSeconds(10));
		}
		else {
			assertEquals("final response", agent.call("exercise the tool boundary").getText());
		}
	}

	private static AssistantMessage.ToolCall toolCall(String id, String name) {
		return new AssistantMessage.ToolCall(id, "function", name, "{}");
	}

	private static List<String> promptToolNames(ScriptedToolModel model, int index) {
		return ((ToolCallingChatOptions) model.prompts.get(index).getOptions()).getToolCallbacks().stream()
				.map(tool -> tool.getToolDefinition().name()).toList();
	}

	private static List<ToolResultPart> toolResults(ScriptedToolModel model, int promptIndex) {
		return model.prompts.get(promptIndex).getInstructions().stream()
				.filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
				.reduce((first, last) -> last).orElseThrow().getResults();
	}

	private static class ScriptedToolModel implements ChatModel {

		private final List<Prompt> prompts = new ArrayList<>();
		private final List<List<AssistantMessage.ToolCall>> batches;

		private ScriptedToolModel(List<List<AssistantMessage.ToolCall>> batches) {
			this.batches = batches;
		}

		@Override
		public ToolCallingChatOptions getOptions() {
			return ToolCallingChatOptions.builder().build();
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			int index = prompts.size();
			prompts.add(prompt);
			var output = index < batches.size() ? AssistantMessage.builder().toolCalls(batches.get(index)).build()
					: new AssistantMessage("final response");
			return new ChatResponse(List.of(new Generation(output)));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}
	}

	private static final class ScopedTools {

		private final AtomicInteger allowedCalls = new AtomicInteger();
		private final AtomicInteger excludedCalls = new AtomicInteger();

		@Tool(description = "An allowed test tool")
		String allowed() {
			allowedCalls.incrementAndGet();
			return "allowed";
		}

		@Tool(description = "A tool that may be excluded")
		String excluded() {
			excludedCalls.incrementAndGet();
			return "excluded";
		}
	}

	private static ChatModel alwaysTwoToolCalls() {
		return prompt -> new BatchToolChatModel().call(prompt);
	}

	private static final class ConfirmationTools {

		private final AtomicInteger executions = new AtomicInteger();

		@Tool(name = "boundary_tool", description = "Confirm each tool call", requiresConfirmation = true)
		String confirmedTool() {
			executions.incrementAndGet();
			return "approved";
		}

	}

	private static final class BatchToolChatModel implements ChatModel {

		private static final OpaquePayload SIGNATURE = new OpaquePayload("fixture", "signature", "redacted");
		private final AtomicInteger callCount = new AtomicInteger();
		private final AtomicReference<Prompt> followup = new AtomicReference<>();

		private final String firstId;
		private final String secondId;

		private BatchToolChatModel() {
			this("first", "second");
		}

		private BatchToolChatModel(String firstId, String secondId) {
			this.firstId = firstId;
			this.secondId = secondId;
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			if (callCount.incrementAndGet() == 1) {
				var first = new AssistantMessage.ToolCall(firstId, "function", "boundary_tool", "{}");
				var second = new AssistantMessage.ToolCall(secondId, "function", "boundary_tool", "{}");
				return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
						.parts(List.of(ReasoningPart.of("reasoning"), ToolCallPart.of(first), new ToolCallPart(second, SIGNATURE, Map.of())))
						.build())));
			}
			followup.set(prompt);
			return new ChatResponse(List.of(new Generation(new AssistantMessage("final response"))));
		}

	}

	private static final class ToolCallThenFinalChatModel implements ChatModel {

		private final AtomicInteger callCount = new AtomicInteger();

		@Override
		public ChatResponse call(Prompt prompt) {
			if (callCount.incrementAndGet() == 1) {
				AssistantMessage.ToolCall toolCall = new AssistantMessage.ToolCall("call-1", "function",
						"boundary_tool", "{}");
				return new ChatResponse(List.of(new Generation(
						AssistantMessage.builder().content("").toolCalls(List.of(toolCall)).build())));
			}
			return new ChatResponse(List.of(new Generation(new AssistantMessage("final response"))));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}
	}

	private static final class FixedResponseChatModel implements ChatModel {

		private final String response;

		private FixedResponseChatModel(String response) {
			this.response = response;
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			return new ChatResponse(List.of(new Generation(new AssistantMessage(this.response))));
		}
	}

	private static final class CapturingModelInterceptor extends ModelInterceptor {

		private final AtomicReference<ModelRequest> capturedRequest;

		private CapturingModelInterceptor(AtomicReference<ModelRequest> capturedRequest) {
			this.capturedRequest = capturedRequest;
		}

		@Override
		public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
			this.capturedRequest.set(request);
			return handler.call(request);
		}

		@Override
		public String getName() {
			return "capturing-model-interceptor";
		}
	}

	private static final class BoundaryTools {

		private final AtomicInteger agentToolNodeExecutions = new AtomicInteger();

		private final AtomicInteger chatClientAdvisorExecutions = new AtomicInteger();

		@Tool(name = "boundary_tool", description = "Boundary test tool")
		String boundaryTool(ToolContext toolContext) {
			if (ToolContextHelper.getConfig(toolContext).isPresent()) {
				agentToolNodeExecutions.incrementAndGet();
			}
			else {
				chatClientAdvisorExecutions.incrementAndGet();
			}
			return "tool result";
		}
	}

}
