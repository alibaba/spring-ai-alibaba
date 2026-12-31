/*
 * Copyright 2024-2026 the original author or authors.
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

package com.alibaba.cloud.ai.graph.agent;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.agent.flow.agent.FlowAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.LlmRoutingAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.LoopAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.ParallelAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.SequentialAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.loop.LoopMode;
import com.alibaba.cloud.ai.graph.agent.flow.builder.FlowGraphBuilder.FlowGraphConfig;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.alibaba.cloud.ai.graph.agent.hook.ModelHook;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.function.FunctionToolCallback;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.alibaba.cloud.ai.graph.RunnableConfig.AGENT_MODEL_NAME;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowCompositionTest {

	@Test
	void reactAgentForwardsNestedRulesToTheEnclosingGraph() throws Exception {
		var strategies = KeyStrategy.builder().addPrefixStrategy("trace.", KeyStrategy.APPEND).build();
		var inner = new StateGraph(strategies)
			.addNode("record", node_async(state -> Map.of("trace.a", List.of("recorded"))))
			.addEdge(START, "record").addEdge("record", END);
		var agent = ReactAgent.builder().name("worker").model(new RecordingModel(prompt -> "ok")).build();
		agent.compiledGraph = new StateGraph().addNode("inner", inner)
			.addEdge(START, "inner").addEdge("inner", END).compile();
		var parent = new StateGraph().addNode("worker", agent.asNode(true, false))
			.addEdge(START, "worker").addEdge("worker", END).compile();
		assertThat(parent.getKeyStrategyRules()).containsExactlyElementsOf(strategies.rules());
	}

	@Test
	void streamsAnAgentWithOnlyWorkflowInputAndLeavesBusinessStateForTheNextNode() throws Exception {
		var model = new RecordingModel(prompt -> "agent:" + prompt.getUserMessage().getText());
		var worker = ReactAgent.builder().name("worker").outputKey("answer").model(model).build();
		var workflow = new StateGraph(() -> Map.of("audit", new AppendStrategy()))
				.addNode("prepare", node_async(state -> Map.of("audit", "prepared")))
				.addNode("worker", worker.asNode(true, false))
				.addNode("consume", node_async(state -> Map.of("consumed", text(state, "answer"))))
				.addEdge(START, "prepare").addEdge("prepare", "worker").addEdge("worker", "consume")
				.addEdge("consume", END).compile();

		var events = workflow.stream(Map.of("input", "workflow question", "audit", List.of("before")))
				.collectList().block(Duration.ofSeconds(6));

		assertThat(model.prompts).hasSize(1);
		assertThat(model.prompts.get(0).getUserMessage().getText()).isEqualTo("workflow question");
		assertThat(finalState(events).value("audit").orElseThrow()).isEqualTo(List.of("before", "prepared"));
		assertThat(finalState(events).value("consumed").orElseThrow()).isEqualTo("agent:workflow question");
		assertThat(modelChunks(events)).containsExactly("agent", ":workflow question");
	}

	@Test
	void passesBusinessOutputsThroughNestedSequentialAgentsWithoutReappendingHistory() throws Exception {
		var producer = ReactAgent.builder().name("producer").model(new RecordingModel(prompt -> "document-42"))
				.outputKey("document").build();
		var consumer = new RecordingModel(prompt -> "approved");
		var reviewer = ReactAgent.builder().name("reviewer").model(consumer).instruction("Review {document}")
				.includeContents(false).outputKey("decision").build();
		var nested = SequentialAgent.builder().name("nested").subAgents(List.of(producer, reviewer)).build();
		var finalizer = ReactAgent.builder().name("finalizer").model(new RecordingModel(prompt -> "final"))
				.instruction("Decision {decision}").outputKey("summary").build();
		var root = SequentialAgent.builder().name("sequence").subAgents(List.of(nested, finalizer)).build();

		var result = root.invoke("private input").orElseThrow();

		assertThat(text(result, "document")).isEqualTo("document-42");
		assertThat(text(result, "decision")).isEqualTo("approved");
		assertThat(text(result, "summary")).isEqualTo("final");
		assertThat(consumer.prompts.get(0).getInstructions()).extracting(Message::getText)
				.contains("Review document-42").doesNotContain("private input", "document-42");
		assertThat(result.<List<Message>>value("messages").orElseThrow().stream().map(Message::getText))
				.containsExactly("private input", "document-42", "approved", "final");
	}

	@Test
	void repeatsAnAgentInAConditionalWorkflowWithTheLatestBusinessVariables() throws Exception {
		var model = new RecordingModel(prompt -> "round " + lastMessage(prompt));
		var agent = ReactAgent.builder().name("worker").model(model).instruction("Try {round}").outputKey("answer").build();
		var workflow = new StateGraph()
				.addNode("prepare", node_async(state -> Map.of("round", state.value("round", 0) + 1)))
				.addNode("worker", agent.asNode(false, false))
				.addEdge(START, "prepare").addEdge("prepare", "worker")
				.addConditionalEdges("worker", edge_async(state -> state.value("round", 0) < 2 ? "again" : "done"),
						Map.of("again", "prepare", "done", END))
				.compile();

		var events = workflow.stream(Map.of("input", "initial")).collectList().block(Duration.ofSeconds(6));

		assertThat(model.prompts.stream().map(WorkflowCompositionTest::lastMessage))
				.containsExactly("Try 1", "Try 2");
		assertThat(text(finalState(events), "answer")).isEqualTo("round Try 2");
		assertThat(modelChunks(events)).containsExactly("round", " Try 1", "round", " Try 2");
	}

	@Test
	void preservesParallelOutputsWithAppendReducersAndDeterministicAggregation() throws Exception {
		var left = ReactAgent.builder().name("left").outputKey("left_result")
				.outputKeyStrategy(new AppendStrategy()).model(new RecordingModel(prompt -> "left")).build();
		var right = ReactAgent.builder().name("right").outputKey("right_result")
				.model(new RecordingModel(prompt -> "right")).build();
		var parallel = ParallelAgent.builder().name("parallel").subAgents(List.of(left, right))
				.mergeOutputKey("combined").build();

		var events = parallel.stream("work").collectList().block(Duration.ofSeconds(6));
		var state = finalState(events);

		assertThat(state.<List<Message>>value("left_result").orElseThrow()).extracting(Message::getText)
				.containsExactly("left");
		assertThat(text(state, "right_result")).isEqualTo("right");
		assertThat(state.<Map<String, Object>>value("combined").orElseThrow()).containsKeys("left_result", "right_result");
		assertThat(modelChunks(events)).containsExactlyInAnyOrder("left", "right");
	}

	@Test
	void loopHonorsTheChildContextAndReasoningOptions() throws Exception {
		var model = new RecordingModel(prompt -> "iteration");
		var worker = ReactAgent.builder().name("worker").instruction("run an iteration")
				.includeContents(false).returnReasoningContents(false).model(model).outputKey("answer").build();
		var loop = LoopAgent.builder().name("loop").subAgent(worker).loopStrategy(LoopMode.count(2)).build();

		var events = loop.stream("private input").collectList().block(Duration.ofSeconds(6));

		assertThat(model.prompts).hasSize(2).allSatisfy(prompt ->
				assertThat(prompt.getInstructions()).extracting(Message::getText).containsExactly("run an iteration"));
		assertThat(finalState(events).<List<Message>>value("messages").orElseThrow().stream().map(Message::getText))
				.containsExactly("private input", "iteration", "iteration");
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void loopRunsModelHooksOnlyAroundDispatchedIterations(boolean withAgentHook) throws Exception {
		var calls = new CopyOnWriteArrayList<String>();
		var model = new RecordingModel(prompt -> {
			calls.add("worker");
			return "done";
		});
		var worker = ReactAgent.builder().name("worker").model(model).build();
		var builder = LoopAgent.builder().name("loop").subAgent(worker).loopStrategy(LoopMode.count(3));
		if (withAgentHook) {
			builder.hooks(new AgentHook() {
				@Override
				public String getName() {
					return "audit";
				}

				@Override
				public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
					calls.add("beforeAgent");
					return CompletableFuture.completedFuture(Map.of());
				}
			});
		}

		builder.hooks(iterationObserver(calls)).build().invoke("work").orElseThrow();

		if (withAgentHook) {
			assertThat(calls).startsWith("beforeAgent");
		}
		assertThat(calls.subList(withAgentHook ? 1 : 0, calls.size())).containsExactly(
				"beforeModel", "worker", "afterModel",
				"beforeModel", "worker", "afterModel",
				"beforeModel", "worker", "afterModel");
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void loopConsumesAfterModelEndBeforeCleanup(boolean stream) throws Exception {
		var model = new RecordingModel(prompt -> "done");
		var worker = ReactAgent.builder().name("worker").model(model).build();
		var calls = new CopyOnWriteArrayList<String>();
		var cleanup = new AgentHook() {
			@Override
			public String getName() {
				return "cleanup";
			}

			@Override
			public CompletableFuture<Map<String, Object>> afterAgent(OverAllState state, RunnableConfig config) {
				calls.add("afterAgent");
				assertThat(state.value("jump_to")).isEmpty();
				return CompletableFuture.completedFuture(Map.of());
			}
		};
		var loop = LoopAgent.builder().name("loop").subAgent(worker).loopStrategy(LoopMode.count(3))
				.hooks(new AfterModelStop(Map.of("jump_to", JumpTo.end)), iterationObserver(calls), cleanup).build();

		var result = stream ? finalState(loop.stream("work").collectList().block(Duration.ofSeconds(6)))
				: loop.invoke("work").orElseThrow();

		assertThat(model.prompts).hasSize(1);
		assertThat(calls).containsExactly("beforeModel", "afterAgent");
		assertThat(result.value("jump_to")).isEmpty();
		assertThat(result.<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
				.containsExactly("work", "done");
	}

	@Test
	void loopIgnoresAnEndJumpInheritedByAnAfterModelHook() throws Exception {
		var model = new RecordingModel(prompt -> "done");
		var worker = ReactAgent.builder().name("worker").model(model).build();
		var loop = LoopAgent.builder().name("loop").subAgent(worker).loopStrategy(LoopMode.count(3))
				.hooks(new AfterModelStop(Map.of())).build();

		var result = loop.invoke(Map.of("input", "work", "jump_to", "end")).orElseThrow();

		assertThat(model.prompts).hasSize(3);
		assertThat(result.value("jump_to")).isEmpty();
	}

	@Test
	void zeroCountSkipsModelHooksAndWorker() throws Exception {
		var calls = new CopyOnWriteArrayList<String>();
		var model = new RecordingModel(prompt -> "unexpected");
		var worker = ReactAgent.builder().name("worker").model(model).build();
		var loop = LoopAgent.builder().name("loop").subAgent(worker).loopStrategy(LoopMode.count(0))
				.hooks(iterationObserver(calls)).build();

		loop.invoke("work").orElseThrow();

		assertThat(calls).isEmpty();
		assertThat(model.prompts).isEmpty();
	}

	@Test
	void loopChecksTheInitialConditionBeforeModelHooks() throws Exception {
		var calls = new CopyOnWriteArrayList<String>();
		var model = new RecordingModel(prompt -> "unexpected");
		var worker = ReactAgent.builder().name("worker").model(model).build();
		var loop = LoopAgent.builder().name("loop").subAgent(worker).loopStrategy(LoopMode.condition(messages -> {
			calls.add("condition");
			return true;
		})).hooks(iterationObserver(calls)).build();

		loop.stream("work").blockLast(Duration.ofSeconds(6));

		assertThat(calls).containsExactly("condition");
		assertThat(model.prompts).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void anArrayLoopMakesEachItemTheCurrentUserMessage(boolean withModelHook) throws Exception {
		var model = new RecordingModel(prompt -> "handled " + prompt.getUserMessage().getText());
		var worker = ReactAgent.builder().name("worker").model(model).outputKey("answer")
				.outputKeyStrategy(new AppendStrategy()).build();
		var builder = LoopAgent.builder().name("items").subAgent(worker).loopStrategy(LoopMode.array());
		var calls = new CopyOnWriteArrayList<String>();
		if (withModelHook) {
			builder.hooks(iterationObserver(calls));
		}
		var loop = builder.build();

		var events = loop.stream("[\"first\", \"second\"]").collectList().block(Duration.ofSeconds(6));

		assertThat(model.prompts).extracting(prompt -> prompt.getUserMessage().getText()).containsExactly("first", "second");
		if (withModelHook) {
			assertThat(calls).containsExactly("beforeModel", "afterModel", "beforeModel", "afterModel");
		}
		assertThat(finalState(events).<List<Message>>value("answer").orElseThrow()).extracting(Message::getText)
				.containsExactly("handled first", "handled second");
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void onlyTheWriterSeesItsRejectedDraftAndFeedback(boolean stream) throws Exception {
		var source = new RecordingModel(prompt -> "source");
		var drafts = new AtomicInteger();
		var writer = new RecordingModel(prompt -> "draft " + drafts.incrementAndGet());
		var reader = new RecordingModel(prompt -> "published");
		var sequence = SequentialAgent.builder().name("publish").subAgents(List.of(
				ReactAgent.builder().name("lookup").model(source).outputKey("fact").build(),
				ReactAgent.builder().name("writer").model(writer).instruction("Use {fact}").outputKey("draft")
						.returnReasoningContents(true).build(),
				ReactAgent.builder().name("reader").model(reader).instruction("Read {draft}").includeContents(true).build()))
				.reviewOutput("writer", 1).saver(new MemorySaver()).build();
		var run = RunnableConfig.builder().threadId("review").build();

		var output = stream ? sequence.stream("question", run).blockLast(Duration.ofSeconds(6))
				: sequence.invokeAndGetOutput("question", run).orElseThrow();
		var first = OutputReview.from((InterruptionMetadata) output).orElseThrow();
		assertThat(first.text()).isEqualTo("draft 1");
		assertThat(first.revision()).isZero();
		assertThat(output.state().value("draft")).isEmpty();
		assertThat(output.state().<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
				.containsExactly("question", "source");
		assertThat(reader.prompts).isEmpty();

		sequence.invokeAndGetOutput(Map.of(), first.revise(run, "cite the source"));
		var second = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		assertThat(second.text()).isEqualTo("draft 2");
		assertThat(second.revision()).isOne();
		assertThat(second.interruptionId()).isNotEqualTo(first.interruptionId());
		assertThat(writer.prompts.get(1).getInstructions()).extracting(Message::getText)
				.containsSubsequence("question", "source", "draft 1", "cite the source", "Use source");
		assertThat(reader.prompts).isEmpty();
		assertThatThrownBy(() -> sequence.invoke(Map.of(), first.approve(run)))
				.hasMessageContaining("No pending interruption");
		assertThatThrownBy(() -> sequence.invoke(Map.of(), second.revise(run, "rewrite again")))
				.hasMessageContaining("Revision limit");

		var result = sequence.invoke(Map.of(), second.approve(run)).orElseThrow();
		assertThat(text(result, "draft")).isEqualTo("draft 2");
		assertThat(result.<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
				.containsExactly("question", "source", "draft 2", "published");
		assertThat(reader.prompts.get(0).getInstructions()).extracting(Message::getText)
				.containsExactly("question", "source", "draft 2", "Read draft 2");
		assertThat(sequence.getPendingInterruption(run)).isEmpty();
		assertThatThrownBy(() -> sequence.invoke(Map.of(), second.approve(run)))
				.hasMessageContaining("No pending interruption");
		assertThat(source.prompts).hasSize(1);
		assertThat(writer.prompts).hasSize(2);
		assertThat(reader.prompts).hasSize(1);
	}

	@Test
	void aDecisionIsBoundToThePersistedTextAndThread(@TempDir Path directory) throws Exception {
		var model = new RecordingModel(prompt -> "original");
		var run = RunnableConfig.builder().threadId("original").build();
		var other = RunnableConfig.builder().threadId("other").build();
		var sequence = reviewedWriter(model, directory);
		sequence.invoke("first", run);
		sequence.invoke("second", other);
		var first = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		var restored = reviewedWriter(model, directory);
		assertThatThrownBy(() -> restored.invoke(Map.of(), first.approve(other)))
				.hasMessageContaining("No pending interruption");
		assertThatThrownBy(() -> first.revise(run, "  ")).hasMessageContaining("feedback");
		var forged = new OutputReview(first.agentName(), "edited", first.revision(), first.interruptionId());
		assertThatThrownBy(() -> restored.invoke(Map.of(), forged.approve(run))).hasMessageContaining("does not match");
		restored.invoke(Map.of(), run.withResume());
		restored.invoke(Map.of(), run.withResumeIfPending(first.interruptionId()));
		assertThat(OutputReview.from(restored.getPendingInterruption(run).orElseThrow())).contains(first);

		restored.getAndCompileGraph().updateState(run, Map.of("draft", "edited checkpoint"), null);
		var completed = restored.invoke(Map.of("draft", "edited input"), first.approve(run)).orElseThrow();
		assertThat(text(completed, "draft")).isEqualTo("original");
		assertThat(completed.<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
				.containsExactly("first", "original");
		assertThat(restored.getPendingInterruption(other)).isPresent();
		assertThat(model.prompts).hasSize(2);
	}

	private static SequentialAgent reviewedWriter(RecordingModel model, Path directory) {
		var writer = ReactAgent.builder().name("writer").model(model).outputKey("draft").build();
		return SequentialAgent.builder().name("sequence").subAgents(List.of(writer)).reviewOutput("writer", 0)
				.saver(FileSystemSaver.builder().targetFolder(directory).build()).build();
	}

	@Test
	void eachReviewedChildRequiresItsOwnDecision() throws Exception {
		var model = new RecordingModel(prompt -> "answer");
		var sequence = SequentialAgent.builder().name("two").subAgents(List.of(
				ReactAgent.builder().name("one").model(model).outputKey("a").build(),
				ReactAgent.builder().name("two_writer").model(model).outputKey("b").build()))
				.reviewOutput("one", 1).reviewOutput("two_writer", 0).build();
		var run = RunnableConfig.builder().threadId("two").build();
		sequence.invoke("request", run);
		var first = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		var original = sequence.getCurrentState(run).config().checkPointId().orElseThrow();
		sequence.invoke(Map.of(), first.approve(run));
		var next = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		assertThat(next.agentName()).isEqualTo("two_writer");
		assertThatThrownBy(() -> sequence.invoke(Map.of(), first.approve(run).withCheckPointId(original)))
				.hasMessageContaining("No pending interruption");
		assertThatThrownBy(() -> sequence.invoke(Map.of(), first.approve(run)))
				.hasMessageContaining("No pending interruption");
		var approved = sequence.invoke(Map.of(), next.approve(run)).orElseThrow();
		assertThat(text(approved, "a")).isEqualTo("answer");
		assertThat(text(approved, "b")).isEqualTo("answer");
		assertThat(model.prompts).hasSize(2);
	}

	@Test
	void aRevisionRespectsTheWritersHistorySettingAndCannotPublishAnEmptyAnswer() throws Exception {
		var attempts = new AtomicInteger();
		var model = new RecordingModel(prompt -> attempts.incrementAndGet() == 1 ? "first" : " ");
		var writer = ReactAgent.builder().name("writer").instruction("Write the update").model(model)
				.includeContents(false).outputKey("draft").build();
		var sequence = SequentialAgent.builder().name("publish").subAgents(List.of(writer))
				.reviewOutput("writer", 1).build();
		var run = RunnableConfig.builder().threadId("private").build();
		sequence.invoke("private history", run);
		var first = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		assertThatThrownBy(() -> sequence.invoke(Map.of(), first.revise(run, "fix wording")))
				.hasMessageContaining("completed text answer");
		assertThat(model.prompts.get(1).getInstructions()).extracting(Message::getText)
				.containsExactly("first", "fix wording", "Write the update");
		assertThat(sequence.getCurrentState(run).state().value("draft")).isEmpty();
		assertThat(OutputReview.from(sequence.getPendingInterruption(run).orElseThrow())).contains(first);
	}

	@Test
	void failedRevisionsKeepTheOriginalReviewAndBudget() throws Exception {
		var model = new ChatModel() {
			private int calls;

			@Override
			public ChatResponse call(Prompt prompt) {
				return switch (++calls) {
					case 1 -> RecordingModel.response("original");
					case 2 -> throw new IllegalStateException("network timeout");
					case 3 -> new ChatResponse(List.of());
					default -> RecordingModel.response("Exception: a real answer");
				};
			}
		};
		var writer = ReactAgent.builder().name("writer").model(model).outputKey("draft").build();
		var sequence = SequentialAgent.builder().name("publish").subAgents(List.of(writer)).reviewOutput("writer", 1).build();
		var run = RunnableConfig.builder().threadId("retry").build();
		sequence.invoke("question", run);
		var review = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		for (String error : List.of("network timeout", "No model output")) {
			assertThatThrownBy(() -> sequence.invoke(Map.of(), review.revise(run, "rewrite"))).hasMessageContaining(error);
			assertThat(OutputReview.from(sequence.getPendingInterruption(run).orElseThrow())).contains(review);
		}
		sequence.invoke(Map.of(), review.revise(run, "rewrite"));
		var revised = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		assertThat(revised.text()).isEqualTo("Exception: a real answer");
		assertThat(revised.revision()).isOne();
	}

	@Test
	void reviewRequiresATopLevelSequenceAndAnExclusiveThread() throws Exception {
		var model = new RecordingModel(prompt -> "draft");
		var writer = ReactAgent.builder().name("writer").model(model).outputKey("draft").build();
		var builder = SequentialAgent.builder().name("sequence").subAgents(List.of(writer)).reviewOutput("writer", 1);
		var sequence = builder.build();
		assertThatThrownBy(sequence::asNode).hasMessageContaining("top-level");
		assertThatThrownBy(() -> sequence.invoke("question")).hasMessageContaining("threadId");
		assertThatThrownBy(() -> sequence.stream("question", RunnableConfig.builder().threadId(" ").build())
				.blockLast(Duration.ofSeconds(6))).hasMessageContaining("threadId");
		var run = RunnableConfig.builder().threadId("named").build();
		var outer = new StateGraph().addNode("inner", sequence.getAndCompileGraph())
				.addEdge(START, "inner").addEdge("inner", END).compile();
		assertThatThrownBy(() -> outer.invoke(Map.of("input", "question"), run)).hasMessageContaining("top-level");
		var legacy = builder.saver(MemorySaver.builder().managedCheckpoints(false).build()).build();
		assertThatThrownBy(() -> legacy.invoke("question", run)).hasMessageContaining("execution lease");
		assertThatThrownBy(() -> legacy.getAndCompileGraph().invoke(Map.of("input", "question"), run))
				.hasMessageContaining("execution lease");
		var unlocked = builder.saver(new MemorySaver() {
			@Override
			public boolean requiresExecutionLease(RunnableConfig config) {
				return false;
			}
		}).build();
		assertThatThrownBy(() -> unlocked.invoke("question", run)).hasMessageContaining("execution lease");
		assertThat(model.prompts).isEmpty();

		var plain = SequentialAgent.builder().name("plain").subAgents(List.of(writer))
				.saver(MemorySaver.builder().managedCheckpoints(false).build()).build();
		assertThat(text(plain.invoke("question").orElseThrow(), "draft")).isEqualTo("draft");
	}

	@Test
	void concurrentApprovalsAndRepeatedSubscriptionsDeliverOnce() throws Exception {
		var entered = new CompletableFuture<Void>();
		var release = new CompletableFuture<Void>();
		var visits = new AtomicInteger();
		var listener = new GraphLifecycleListener() {
			@Override
			public void before(String node, Map<String, Object> state, RunnableConfig config, Long time) {
				if ("writer".equals(node) && visits.incrementAndGet() == 2) {
					entered.complete(null);
					release.orTimeout(10, TimeUnit.SECONDS).join();
				}
			}
		};
		var writer = new RecordingModel(prompt -> "draft");
		var reader = new RecordingModel(prompt -> "published");
		var sequence = SequentialAgent.builder().name("publish").subAgents(List.of(
				ReactAgent.builder().name("writer").model(writer).outputKey("draft").build(),
				ReactAgent.builder().name("reader").model(reader).instruction("Read {draft}").build()))
				.reviewOutput("writer", 1).compileConfig(CompileConfig.builder().withLifecycleListener(listener).build()).build();
		var run = RunnableConfig.builder().threadId("approval").build();
		sequence.invoke("question", run);
		var review = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		var resume = sequence.stream(Map.of(), review.approve(run));
		var first = CompletableFuture.supplyAsync(() -> resume.blockLast(Duration.ofSeconds(10)));
		try {
			entered.get(6, TimeUnit.SECONDS);
			assertThatThrownBy(() -> sequence.invoke(Map.of(), review.approve(run))).hasMessageContaining("already active");
		}
		finally {
			release.complete(null);
		}
		assertThat(text(first.get(6, TimeUnit.SECONDS).state(), "draft")).isEqualTo("draft");
		assertThatThrownBy(() -> resume.blockLast(Duration.ofSeconds(6))).hasMessageContaining("No pending interruption");
		assertThat(writer.prompts).hasSize(1);
		assertThat(reader.prompts).hasSize(1);
	}

	@Test
	void aDelayedDecisionCannotRetryAnUnrelatedFailedChild() throws Exception {
		var calls = new AtomicInteger();
		var hook = new AgentHook() {
			@Override
			public String getName() {
				return "publish";
			}

			@Override
			public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
				calls.incrementAndGet();
				return CompletableFuture.failedFuture(new IllegalStateException("publisher unavailable"));
			}
		};
		var model = new RecordingModel(prompt -> "original");
		var writer = ReactAgent.builder().name("writer").model(model).outputKey("draft").build();
		var publisher = ReactAgent.builder().name("publisher").model(model).hooks(hook).build();
		var sequence = SequentialAgent.builder().name("publish").subAgents(List.of(writer, publisher))
				.reviewOutput("writer", 1).build();
		var run = RunnableConfig.builder().threadId("publisher").build();
		sequence.invoke("request", run);
		var first = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
		assertThatThrownBy(() -> sequence.invoke(Map.of(), first.approve(run))).hasMessageContaining("publisher unavailable");
		assertThatThrownBy(() -> sequence.invoke(Map.of(), first.approve(run))).hasMessageContaining("No pending interruption");
		assertThat(calls).hasValue(1);
	}

	@Test
	void rejectsUnreviewableWritersBeforeRunningAnyTools() {
		var writes = new AtomicInteger();
		var tool = FunctionToolCallback.builder("save", (String text) -> writes.incrementAndGet())
				.inputType(String.class).description("Save text").build();
		var model = new RecordingModel(prompt -> "draft");
		var builder = SequentialAgent.builder().name("sequence").reviewOutput("writer", 1);
		for (var writer : List.of(ReactAgent.builder().name("writer").model(model).tools(tool).outputKey("draft").build(),
				ReactAgent.builder().name("writer").model(model).build(),
				ReactAgent.builder().name("writer").model(model).outputKey("draft").outputKeyStrategy(new AppendStrategy()).build(),
				ReactAgent.builder().name("another").model(model).outputKey("draft").build())) {
			assertThatThrownBy(() -> builder.subAgents(List.of(writer)).build()).isInstanceOf(IllegalArgumentException.class);
		}
		assertThatThrownBy(() -> builder.reviewOutput("writer", -1)).isInstanceOf(IllegalArgumentException.class);
		var writer = ReactAgent.builder().name("writer").model(model).outputKey("draft").build();
		var other = ReactAgent.builder().name("other").model(model).outputKey("draft")
				.outputKeyStrategy(new AppendStrategy()).build();
		assertThatThrownBy(() -> builder.subAgents(List.of(writer, other)).build()).hasMessageContaining("Shared output key");
		assertThat(writes).hasValue(0);
		assertThat(model.prompts).isEmpty();
	}

	@Test
	void aConditionalLoopSeesTheLatestReplyFromANestedSequence() throws Exception {
		var attempts = new AtomicInteger();
		var draft = ReactAgent.builder().name("draft").model(new RecordingModel(prompt -> "draft " + attempts.incrementAndGet()))
				.outputKey("draft").build();
		var review = ReactAgent.builder().name("review").model(new RecordingModel(prompt -> attempts.get() == 1 ? "retry" : "ready"))
				.instruction("Review {draft}").outputKey("status").build();
		var sequence = SequentialAgent.builder().name("draft_review").subAgents(List.of(draft, review)).build();
		var loop = LoopAgent.builder().name("retry").subAgent(sequence).loopStrategy(LoopMode.condition(messages ->
				!messages.isEmpty() && "ready".equals(messages.get(messages.size() - 1).getText()))).build();

		var result = loop.invoke("produce a draft").orElseThrow();

		assertThat(attempts.get()).isEqualTo(2);
		assertThat(text(result, "draft")).isEqualTo("draft 2");
		assertThat(text(result, "status")).isEqualTo("ready");
		assertThat(result.<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
				.containsExactly("produce a draft", "draft 1", "retry", "draft 2", "ready");
	}

	@Test
	void aCompiledChildReturnsOnlyItsReducerInputsInExecutionOrder() throws Exception {
		KeyStrategy add = (current, update) -> (current == null ? 0 : (Integer) current) + (Integer) update;
		var child = new StateGraph(() -> Map.of("total", add))
				.addNode("two", node_async(state -> Map.of("total", 2)))
				.addNode("three", node_async(state -> Map.of("total", 3)))
				.addEdge(START, "two").addEdge("two", "three").addEdge("three", END).compile();
		var parent = new StateGraph(() -> Map.of("total", add))
				.addNode("child", child)
				.addEdge(START, "child").addEdge("child", END).compile();

		assertThat(parent.invoke(Map.of("total", 5)).orElseThrow().value("total").orElseThrow()).isEqualTo(10);
	}

	@Test
	void theNextWorkflowTurnOnlyInheritsTheParentHistoryOnce() throws Exception {
		var saver = MemorySaver.builder().build();
		var compile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build()).build();
		var model = new RecordingModel(prompt -> "received " + prompt.getUserMessage().getText());
		var worker = ReactAgent.builder().name("worker").model(model).compileConfig(compile).build();
		var workflow = new StateGraph().addNode("worker", worker.asNode(true, false))
				.addEdge(START, "worker").addEdge("worker", END).compile(compile);
		var run = RunnableConfig.builder().threadId("turns").build();
		workflow.stream(Map.of("messages", List.of(new UserMessage("one"))), run).blockLast(Duration.ofSeconds(6));

		var result = workflow.stream(Map.of("messages", List.of(new UserMessage("two"))), run)
				.blockLast(Duration.ofSeconds(6)).state();

		assertThat(model.prompts.get(1).getInstructions()).extracting(Message::getText)
				.containsExactly("one", "received one", "two");
		assertThat(result.<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
				.containsExactly("one", "received one", "two", "received two");
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void resumesAnAgentNodeFromDiskAndAppliesItsBusinessWritesOnce(boolean taskCheckpoints, @TempDir Path directory)
			throws Exception {
		var writes = new AtomicInteger();
		var model = new RecordingModel(prompt -> "finished");
		var run = RunnableConfig.builder().threadId("workflow").build();

		var first = interruptibleWorkflow(directory, taskCheckpoints, model, writes)
				.stream(Map.of("input", "request", "audit", List.of("before")), run).blockLast(Duration.ofSeconds(6));

		assertThat(first).isInstanceOf(InterruptionMetadata.class);
		assertThat(model.prompts).isEmpty();
		var result = interruptibleWorkflow(directory, taskCheckpoints, model, writes)
				.stream(Map.of(), run.withResume()).blockLast(Duration.ofSeconds(6)).state();

		assertThat(writes.get()).isEqualTo(1);
		assertThat(result.value("audit").orElseThrow()).isEqualTo(List.of("before", "worker started", "worker done", "after"));
		assertThat(text(result, "answer")).isEqualTo("finished");
		assertThat(model.prompts).hasSize(1);
	}

	private static CompiledGraph interruptibleWorkflow(Path directory, boolean taskCheckpoints,
			ChatModel model, AtomicInteger writes) throws Exception {
		var saver = FileSystemSaver.builder().targetFolder(directory).build();
		var compile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
				.taskCheckpoints(taskCheckpoints).build();
		var audit = new AgentHook() {
			@Override
			public String getName() {
				return "audit";
			}

			@Override
			public Map<String, KeyStrategy> getKeyStrategys() {
				return Map.of("audit", new AppendStrategy());
			}

			@Override
			public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
				writes.incrementAndGet();
				return CompletableFuture.completedFuture(Map.of("audit", "worker started"));
			}

			@Override
			public CompletableFuture<Map<String, Object>> afterAgent(OverAllState state, RunnableConfig config) {
				return CompletableFuture.completedFuture(Map.of("audit", "worker done"));
			}
		};
		var worker = ReactAgent.builder().name("worker").model(model).outputKey("answer").hooks(audit)
				.compileConfig(CompileConfig.builder(compile).interruptBefore(AGENT_MODEL_NAME).build()).build();
		return new StateGraph(() -> Map.of("audit", new AppendStrategy()))
				.addNode("worker", worker.asNode(true, false))
				.addNode("finish", node_async(state -> Map.of("audit", "after")))
				.addEdge(START, "worker").addEdge("worker", "finish").addEdge("finish", END).compile(compile);
	}

	@Test
	void usesBusinessStateToRouteACustomFlowAgentInsideAWorkflow() throws Exception {
		var approvalModel = new RecordingModel(prompt -> "approved " + lastMessage(prompt));
		var rejectionModel = new RecordingModel(prompt -> "rejected");
		var approve = ReactAgent.builder().name("approve").model(approvalModel)
				.instruction("Order {orderId}").outputKey("decision").build();
		var reject = ReactAgent.builder().name("reject").model(rejectionModel).outputKey("decision").build();
		var decision = new FlowAgent("decision_flow", "Routes order decisions", null, List.of(approve, reject)) {
			@Override
			protected StateGraph buildSpecificGraph(FlowGraphConfig config) throws GraphStateException {
				return new StateGraph()
						.addNode("classify", node_async(state -> Map.of("approved", state.value("orderTotal", 0) < 100)))
						.addNode("approve", approve.asNode(false, false)).addNode("reject", reject.asNode(false, false))
						.addEdge(START, "classify").addEdge("approve", END).addEdge("reject", END)
						.addConditionalEdges("classify", edge_async(state -> state.value("approved", false) ? "yes" : "no"),
								Map.of("yes", "approve", "no", "reject"));
			}
		};
		var workflow = new StateGraph()
				.addNode("decision_flow", decision.asNode())
				.addNode("record", node_async(state -> Map.of("recorded", text(state, "decision"))))
				.addEdge(START, "decision_flow").addEdge("decision_flow", "record").addEdge("record", END).compile();

		var events = workflow.stream(Map.of("orderId", "42", "orderTotal", 50)).collectList().block(Duration.ofSeconds(6));

		assertThat(finalState(events).value("recorded").orElseThrow()).isEqualTo("approved Order 42");
		assertThat(modelChunks(events)).containsExactly("appro", "ved Order 42");
		assertThat(rejectionModel.prompts).isEmpty();
	}

	@Test
	void keepsTheNestedParallelAgentsConcurrencyLimitWhenUsedInAWorkflow() throws Exception {
		var active = new AtomicInteger();
		var peak = new AtomicInteger();
		ChatModel model = new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				return RecordingModel.response("ready");
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.defer(() -> {
					peak.accumulateAndGet(active.incrementAndGet(), Math::max);
					return Mono.delay(Duration.ofMillis(60))
							.map(ignored -> {
								active.decrementAndGet();
								return call(prompt);
							}).flux();
				});
			}
		};
		var left = ReactAgent.builder().name("left").outputKey("left_result").model(model).build();
		var right = ReactAgent.builder().name("right").outputKey("right_result").model(model).build();
		var parallel = ParallelAgent.builder().name("workers").maxConcurrency(1)
				.subAgents(List.of(left, right)).mergeOutputKey("combined").build();
		var workflow = new StateGraph()
				.addNode("workers", parallel.asNode())
				.addEdge(START, "workers").addEdge("workers", END).compile();

		var result = workflow.stream(Map.of("input", "execute")).blockLast(Duration.ofSeconds(6)).state();

		assertThat(peak.get()).isEqualTo(1);
		assertThat(result.<Map<String, Object>>value("combined").orElseThrow()).containsKeys("left_result", "right_result");
	}

	@Test
	void emitsRoutingSynthesisChunksWithTheMergeNodeAndStoresTheSingleFinalAnswer() throws Exception {
		var routerModel = new RecordingModel(prompt -> {
			if (prompt.getSystemMessage().getText().startsWith("Synthesize these search results")) {
				assertThat(prompt.getSystemMessage().getText()).contains("original question");
				assertThat(prompt.getUserMessage().getText()).contains("left answer", "right answer");
				assertThat(prompt.getUserMessage().getText()).doesNotContain("AssistantMessage");
				return "final answer";
			}
			return """
					{"agents":[{"agent":"left","query":"left query"},{"agent":"right","query":"right query"}]}
					""";
		});
		var left = ReactAgent.builder().name("left").description("Left source").model(new RecordingModel(p -> "left answer"))
				.instruction("{left_input}").outputKey("left_result").outputKeyStrategy(new AppendStrategy()).build();
		var right = ReactAgent.builder().name("right").description("Right source").model(new RecordingModel(p -> "right answer"))
				.instruction("{right_input}").outputKey("right_result").build();
		var router = LlmRoutingAgent.builder().name("routing").model(routerModel).subAgents(List.of(left, right)).build();

		var events = router.stream("original question").collectList().block(Duration.ofSeconds(6));

		assertThat(events.stream().filter(event -> "routing_merge".equals(event.node()))
				.filter(StreamingOutput.class::isInstance).map(StreamingOutput.class::cast)
				.map(event -> event.message().getText())).containsExactly("final", " answer");
		assertThat(finalState(events).value("merged_result").orElseThrow()).isEqualTo("final answer");
	}

	private static OverAllState finalState(List<NodeOutput> events) {
		return events.get(events.size() - 1).state();
	}

	private static String text(OverAllState state, String key) {
		return state.<Message>value(key).orElseThrow().getText();
	}

	private static String lastMessage(Prompt prompt) {
		return prompt.getInstructions().get(prompt.getInstructions().size() - 1).getText();
	}

	private static List<String> modelChunks(List<NodeOutput> events) {
		return events.stream().filter(StreamingOutput.class::isInstance).map(StreamingOutput.class::cast)
				.filter(output -> output.getOutputType() == OutputType.AGENT_MODEL_STREAMING)
				.map(output -> output.message().getText()).toList();
	}

	@HookPositions(HookPosition.AFTER_MODEL)
	private static final class AfterModelStop extends ModelHook {

		private final Map<String, Object> update;

		private AfterModelStop(Map<String, Object> update) {
			this.update = update;
		}

		@Override
		public String getName() {
			return "stop";
		}

		@Override
		public List<JumpTo> canJumpTo() {
			return List.of(JumpTo.end);
		}

		@Override
		public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
			return CompletableFuture.completedFuture(update);
		}
	}

	private static ModelHook iterationObserver(List<String> calls) {
		return new ModelHook() {
			@Override
			public String getName() {
				return "observer";
			}

			@Override
			public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
				calls.add("beforeModel");
				return CompletableFuture.completedFuture(Map.of());
			}

			@Override
			public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
				calls.add("afterModel");
				return CompletableFuture.completedFuture(Map.of());
			}
		};
	}

	private static final class RecordingModel implements ChatModel {

		private final List<Prompt> prompts = new CopyOnWriteArrayList<>();
		private final Function<Prompt, String> answer;

		private RecordingModel(Function<Prompt, String> answer) {
			this.answer = answer;
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			prompts.add(prompt);
			return response(answer.apply(prompt));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			prompts.add(prompt);
			String text = answer.apply(prompt);
			return text.length() <= 5 ? Flux.just(response(text))
					: Flux.just(response(text.substring(0, 5)), response(text.substring(5)));
		}

		private static ChatResponse response(String text) {
			return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
		}

	}

}
