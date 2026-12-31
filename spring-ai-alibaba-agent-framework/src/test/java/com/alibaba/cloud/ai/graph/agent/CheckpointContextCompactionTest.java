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
package com.alibaba.cloud.ai.graph.agent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.alibaba.cloud.ai.graph.agent.context.CheckpointContextCompaction;
import com.alibaba.cloud.ai.graph.agent.context.ContextWindowPolicy;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;

import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CheckpointContextCompactionTest {

	private static final String AGENT = "worker";

	private static final String STATE_KEY = CheckpointContextCompaction.stateKey(AGENT);

	private static final String EARLY = "First long requirement. ".repeat(80);

	private static final String LATER = "Later long requirement. ".repeat(80);

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	private static final Media IMAGE = Media.builder().mimeType(Media.Format.IMAGE_PNG).data("fixture").build();

	@TempDir
	Path directory;

	@Test
	void convertsAnOldCheckpointThenRestoresAndCompactsAgainWithoutChangingHistory() throws Exception {
		var config = RunnableConfig.builder().threadId("thread").build();
		var seed = ReactAgent.builder().name(AGENT).model(prompt -> answer("old answer")).saver(saver()).build();
		seed.call(List.of(new SystemMessage("original instructions"), new UserMessage(EARLY)), config);
		assertThat(seed.getAndCompileGraph().getState(config).state().value(STATE_KEY)).isEmpty();

		var mainRequests = new CopyOnWriteArrayList<Prompt>();
		var summaryRequests = new CopyOnWriteArrayList<Prompt>();
		ChatModel mainModel = prompt -> {
			mainRequests.add(prompt);
			return answer("done");
		};
		var policy = CheckpointContextCompaction.builder(prompt -> {
			summaryRequests.add(prompt);
			return answer("summary version " + summaryRequests.size());
		}, 140).keepRecentTurns(1).build();

		var first = agent(mainModel, policy);
		assertThat(first.call("start next turn", config).getText()).isEqualTo("done");
		assertThat(texts(mainRequests.get(0))).contains("original instructions", "start next turn")
			.anyMatch(text -> text.contains("summary version 1")).doesNotContain(EARLY);
		var firstState = first.getAndCompileGraph().getState(config).state();
		assertThat(firstState.value(STATE_KEY)).isPresent();
		assertThat(firstState.<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
			.contains("original instructions", EARLY, "old answer", "start next turn", "done");

		var restarted = agent(mainModel, policy);
		restarted.call("short follow-up", config);
		assertThat(summaryRequests).hasSize(1);
		assertThat(texts(mainRequests.get(1))).anyMatch(text -> text.contains("summary version 1"))
			.contains("short follow-up").doesNotContain(EARLY);

		restarted.call(List.of(new UserMessage(LATER), new AssistantMessage("later answer"),
				new UserMessage("new task")), config);
		assertThat(summaryRequests).hasSize(2);
		assertThat(texts(summaryRequests.get(1))).anyMatch(text -> text.contains("summary version 1") && text.contains(LATER))
			.noneMatch(text -> text.contains(EARLY));
		assertThat(texts(mainRequests.get(2))).anyMatch(text -> text.contains("summary version 2"))
			.contains("new task").doesNotContain(EARLY, LATER);

		var finalState = restarted.getAndCompileGraph().getState(config).state();
		assertThat(finalState.<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
			.contains(EARLY, LATER, "short follow-up", "new task")
			.noneMatch(text -> text != null && text.startsWith("Summary of earlier conversation"));
	}

	@Test
	void preservesToolPairingAndResumesApprovalAfterTheProcessRestarts() throws Exception {
		var toolCalls = new AtomicInteger();
		var agentCalls = new AtomicInteger();
		var summaryCalls = new AtomicInteger();
		var tool = FunctionToolCallback.builder("approve_tool", (Map<String, Object> input) -> {
			toolCalls.incrementAndGet();
			return "tool done";
		}).description("Requires approval").inputType(Map.class)
			.toolMetadata(ToolMetadata.builder().requiresConfirmation(true).build()).build();
		var policy = CheckpointContextCompaction.builder(prompt -> {
			summaryCalls.incrementAndGet();
			return answer("earlier decisions");
		}, 140).keepRecentTurns(1).build();
		var model = new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				agentCalls.incrementAndGet();
				assertThat(texts(prompt)).anyMatch(text -> text != null && text.contains("earlier decisions"))
					.doesNotContain(EARLY);
				var toolResult = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
					.map(ToolResponseMessage.class::cast).findFirst();
				if (toolResult.isPresent()) {
					assertThat(toolResult.get().getResults()).singleElement().satisfies(result ->
						assertThat(result.id()).isEqualTo("approval-call"));
					return answer("done");
				}
				var call = new AssistantMessage.ToolCall("approval-call", "function", "approve_tool", "{}");
				return new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(call)).build())));
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.just(call(prompt));
			}
		};

		var config = RunnableConfig.builder().threadId("approval").build();
		var beforeRestart = ReactAgent.builder().name(AGENT).model(model).saver(saver()).tools(tool)
			.checkpointContextCompaction(policy).build();
		var pause = beforeRestart.stream(history(), config).blockLast(TIMEOUT);
		assertThat(pause).isInstanceOf(InterruptionMetadata.class);
		assertThat(beforeRestart.getAndCompileGraph().getState(config).state().value(STATE_KEY)).isPresent();
		assertThat(toolCalls).hasValue(0);
		var interruption = (InterruptionMetadata) pause;
		var feedback = InterruptionMetadata.builder(interruption).addToolFeedback(
			ToolFeedback.builder(interruption.toolFeedbacks().get(0)).result(FeedbackResult.APPROVED).build()).build();
		var resumed = RunnableConfig.builder(config).addHumanFeedback(feedback).build();

		var afterRestart = ReactAgent.builder().name(AGENT).model(model).saver(saver()).tools(tool)
			.checkpointContextCompaction(policy).build();
		var saved = afterRestart.getCurrentState(config);
		assertThat(saved.state().value(STATE_KEY)).isPresent();
		assertThat(afterRestart.getPendingInterruption(config).flatMap(InterruptionMetadata::interruptionId))
			.isEqualTo(interruption.interruptionId());
		assertThatThrownBy(() -> afterRestart.call("A conflicting new turn", config))
			.hasStackTraceContaining("The thread has a pending approval");
		assertThat(afterRestart.getCurrentState(config).config().checkPointId()).isEqualTo(saved.config().checkPointId());
		assertThat(toolCalls).hasValue(0);

		var state = afterRestart.stream(Map.of(), resumed).blockLast(TIMEOUT).state();
		assertThat(state.<List<Message>>value("messages").orElseThrow()).extracting(Message::getText)
			.contains(EARLY, "done");
		assertThat(summaryCalls).hasValue(1);
		assertThat(toolCalls).hasValue(1);
		assertThat(agentCalls).hasValue(2);
		assertThat(afterRestart.getPendingInterruption(config)).isEmpty();
		assertThatThrownBy(() -> afterRestart.invokeAndGetOutput(Map.of(), resumed))
			.hasStackTraceContaining("No pending interruption with ID");
		var historical = resumed.withCheckPointId(saved.config().checkPointId().orElseThrow());
		assertThatThrownBy(() -> afterRestart.invokeAndGetOutput(Map.of(), historical))
			.hasStackTraceContaining("No pending interruption with ID");
		assertThat(toolCalls).hasValue(1);
	}

	@Test
	void commitsSuccessfulToolStateWithItsResultsAndReloadsItOnTheSameThread() throws Exception {
		var notes = new AgentHook() {
			@Override
			public String getName() {
				return "notes";
			}

			@Override
			public Map<String, KeyStrategy> getKeyStrategys() {
				return Map.of("notes", new AppendStrategy());
			}
		};
		var appendNote = FunctionToolCallback.builder("append_note",
				(BiFunction<Map<String, String>, ToolContext, String>) (input, context) -> {
					String note = input.get("text");
					ToolContextHelper.getStateForUpdate(context).orElseThrow().put("notes", List.of(note));
					if (note.equals("failed")) {
						throw new IllegalStateException("The note could not be validated");
					}
					return "stored";
				}).description("Append a note").inputType(Map.class).build();
		ChatModel model = prompt -> {
			if (prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance)) {
				return answer("finished");
			}
			var calls = List.of("first", "failed", "last").stream()
					.map(note -> new AssistantMessage.ToolCall(note, "function", "append_note",
							"{\"text\":\"" + note + "\"}")).toList();
			return new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(calls).build())));
		};
		var thread = RunnableConfig.builder().threadId("notes").build();
		var first = ReactAgent.builder().name(AGENT).model(model).saver(saver()).hooks(notes).tools(appendNote)
				.parallelToolExecution(true).build();
		assertThat(first.call("Store the notes", thread).getText()).isEqualTo("finished");

		var restarted = ReactAgent.builder().name(AGENT).model(model).saver(saver()).build();
		var saved = restarted.getCurrentState(thread).state();
		assertThat(saved.<List<String>>value("notes").orElseThrow()).containsExactly("first", "last");
		assertThat(saved.<List<Message>>value("messages").orElseThrow()).filteredOn(ToolResponseMessage.class::isInstance)
				.singleElement().satisfies(message -> assertThat(((ToolResponseMessage) message).getResults())
						.extracting(result -> result.id()).containsExactly("first", "failed", "last"));
	}

	@Test
	void keepsThePriorSummaryWhenGenerationFailsAndIgnoresAStaleBoundary() {
		var failure = new AtomicBoolean();
		var policy = CheckpointContextCompaction.builder(prompt -> {
			if (failure.get()) {
				throw new IllegalStateException("summary unavailable");
			}
			return answer("prior compacted context");
		}, 140).keepRecentTurns(1).build();
		var first = policy.prepare(history(), null);
		assertThat(first.checkpointUpdate()).isNotEmpty();
		failure.set(true);

		var added = new ArrayList<>(history());
		added.add(new AssistantMessage("follow-up answer"));
		added.add(new UserMessage(LATER));
		added.add(new AssistantMessage("later answer"));
		added.add(new UserMessage("next question"));
		var fallback = policy.prepare(added, first.checkpointUpdate());
		assertThat(fallback.checkpointUpdate()).isEmpty();
		assertThat(fallback.messages()).extracting(Message::getText)
			.anyMatch(text -> text.contains("prior compacted context")).contains(LATER).doesNotContain(EARLY);

		added.set(0, new UserMessage("edited old requirement"));
		var stale = policy.prepare(added, first.checkpointUpdate());
		assertThat(stale.checkpointUpdate()).isEmpty();
		assertThat(stale.messages()).isEqualTo(added);
	}

	@Test
	void compactsOnlyTheTextPrefixAndRestoresTheImageTurnAfterRestart() throws Exception {
		var config = RunnableConfig.builder().threadId("image").build();
		var requests = new CopyOnWriteArrayList<Prompt>();
		ChatModel model = prompt -> {
			requests.add(prompt);
			return answer("done");
		};
		var summaries = new CopyOnWriteArrayList<Prompt>();
		var policy = CheckpointContextCompaction.builder(prompt -> {
			summaries.add(prompt);
			return answer("earlier decisions");
		}, 140).keepRecentTurns(1).build();

		var image = UserMessage.builder().text(LATER).media(IMAGE).build();
		agent(model, policy).call(List.of(new UserMessage(EARLY), new AssistantMessage("first answer"), image,
				new AssistantMessage("image answer"), new UserMessage("describe it")), config);
		var restarted = agent(model, policy);
		restarted.call("what color was it?", config);

		assertThat(requests).hasSize(2).allSatisfy(prompt -> {
			assertThat(texts(prompt)).anyMatch(text -> text.contains("earlier decisions"))
				.contains(LATER, "image answer").doesNotContain(EARLY);
			assertThat(prompt.getInstructions())
				.anyMatch(message -> message instanceof UserMessage user && user.getMedia().contains(IMAGE));
		});
		assertThat(summaries).singleElement().satisfies(prompt -> {
			assertThat(texts(prompt)).anyMatch(text -> text.contains(EARLY)).noneMatch(text -> text.contains(LATER));
			assertThat(prompt.getUserMessage().getMedia()).isEmpty();
		});
		var history = restarted.getCurrentState(config).state().<List<Message>>value("messages").orElseThrow();
		assertThat(history).extracting(Message::getText).contains(EARLY, LATER);
		assertThat(history)
			.anyMatch(message -> message instanceof UserMessage user && user.getMedia().contains(IMAGE));
	}

	@Test
	void compactsTextBetweenImagesAndAfterThemAcrossRestarts() throws Exception {
		var thread = RunnableConfig.builder().threadId("segments").build();
		var requests = new CopyOnWriteArrayList<Prompt>();
		var summaries = new CopyOnWriteArrayList<String>();
		ChatModel model = prompt -> {
			requests.add(prompt);
			return answer("done");
		};
		var policy = CheckpointContextCompaction.builder(prompt -> {
			assertThat(prompt.getUserMessage().getMedia()).isEmpty();
			summaries.add(prompt.getUserMessage().getText());
			return answer("segment " + summaries.size());
		}, 140).keepRecentTurns(1).build();

		var first = UserMessage.builder().text("first image").media(IMAGE).build();
		var second = UserMessage.builder().text("second image").media(IMAGE).build();
		agent(model, policy).call(List.of(first, new AssistantMessage("first caption"), new UserMessage(EARLY),
				new AssistantMessage("early answer"), second, new AssistantMessage("second caption"),
				new UserMessage(LATER + LATER), new AssistantMessage("later answer"),
				new UserMessage("compare")), thread);
		assertThat(summaries).singleElement().asString().contains(LATER).doesNotContain(EARLY, "caption", "image");
		assertThat(texts(requests.get(0))).containsSubsequence("first image", EARLY, "second image",
				"Summary of earlier conversation:\nsegment 1", "compare");

		agent(model, policy).call("compare again", thread);
		var reopened = agent(model, policy);
		reopened.call("follow up", thread);
		assertThat(summaries).hasSize(2);
		assertThat(summaries.get(1)).contains(EARLY).doesNotContain(LATER, "segment 1", "caption", "image");
		assertThat(texts(requests.get(2))).containsSubsequence("first image", "first caption",
				"Summary of earlier conversation:\nsegment 2", "second image", "second caption",
				"Summary of earlier conversation:\nsegment 1", "compare", "compare again", "follow up");
		assertThat(requests.get(2).getUserMessages()).filteredOn(user -> !user.getMedia().isEmpty()).hasSize(2);
		var history = reopened.getCurrentState(thread).state().<List<Message>>value("messages").orElseThrow();
		assertThat(history).extracting(Message::getText)
			.containsSubsequence("first image", EARLY, "second image", LATER + LATER);
	}

	@Test
	void extendsOnlyTheTextAfterMediaAndKeepsThePreviousViewOnFailure() {
		var prompts = new ArrayList<String>();
		var policy = CheckpointContextCompaction.builder(prompt -> {
			prompts.add(prompt.getUserMessage().getText());
			return answer(prompts.size() == 2 ? "" : "summary " + prompts.size());
		}, 140).keepRecentTurns(1).build();
		var image = UserMessage.builder().text("image").media(IMAGE).build();
		var history = new ArrayList<Message>(List.of(image, new AssistantMessage("caption"), new UserMessage(EARLY),
				new AssistantMessage("answer"), new UserMessage(LATER)));
		var first = policy.prepare(history, null);
		assertThat(first.checkpointUpdate()).isNotEmpty();
		history.add(new AssistantMessage("later answer"));
		history.add(new UserMessage("next"));
		var failed = policy.prepare(history, first.checkpointUpdate());
		assertThat(failed.checkpointUpdate()).isEmpty();
		assertThat(failed.messages()).extracting(Message::getText).contains("image", "caption", LATER)
			.doesNotContain(EARLY);
		var extended = policy.prepare(history, first.checkpointUpdate());
		assertThat(prompts.get(2)).contains("summary 1", LATER).doesNotContain("caption", EARLY);
		assertThat(extended.messages()).extracting(Message::getText).containsExactly("image", "caption",
				"Summary of earlier conversation:\nsummary 3", "next");
	}

	@Test
	void restoresVersionOneAndRejectsStaleOrOverlappingSegments() {
		var policy = CheckpointContextCompaction.builder(prompt -> answer("summary"), 140).keepRecentTurns(1).build();
		var image = UserMessage.builder().text("image").media(IMAGE).build();
		var history = new ArrayList<Message>(List.of(new UserMessage(EARLY), new AssistantMessage("answer"), image));
		// Pin the original v1 writer's output so a matching change in both reader and writer cannot mask a break.
		var legacy = Map.of("version", 1, "retainedFrom", 2, "text", "summary",
				"fingerprint", "9868710b9002da7781e6bb8fc72169581482a0d9517bed1fe69aa47cd43cadad");
		assertThat(policy.prepare(history, null).checkpointUpdate()).isEqualTo(legacy);
		history.addAll(List.of(new AssistantMessage("caption"), new UserMessage(LATER), new AssistantMessage("done"),
				new UserMessage("next")));
		var next = policy.prepare(history, legacy);
		assertThat(next.messages()).extracting(Message::getText).doesNotContain(EARLY, LATER);
		var record = next.checkpointUpdate();
		assertThat(record).containsEntry("version", 2);
		var restoreOnly = CheckpointContextCompaction.builder(prompt -> answer("unused"), Integer.MAX_VALUE).build();
		assertThat(restoreOnly.prepare(history, record).messages()).isEqualTo(next.messages());
		var segments = (List<?>) record.get("segments");
		var invalid = new HashMap<>(record);
		invalid.put("segments", List.of(segments.get(1)));
		assertThat(restoreOnly.prepare(history, invalid).messages()).isEqualTo(history);
		invalid.put("segments", List.of(segments.get(0), segments.get(0)));
		assertThat(restoreOnly.prepare(history, invalid).messages()).isEqualTo(history);
		history.set(4, UserMessage.builder().text(LATER).media(IMAGE).build());
		assertThat(restoreOnly.prepare(history, record).messages()).isEqualTo(history);
	}

	@Test
	void keepsTheEntireToolExchangeWhenAResultContainsMedia() {
		var policy = CheckpointContextCompaction.builder(prompt -> answer("summary"), 140).keepRecentTurns(1).build();
		var call = new AssistantMessage.ToolCall("image", "function", "generate", "{}");
		var result = new ToolResultPart("image", "generate", List.of(TextPart.of("caption"), MediaPart.of(IMAGE)),
				false, null, Map.of());
		var assistant = AssistantMessage.builder().toolCalls(List.of(call)).build();
		List<Message> history = List.of(new UserMessage(EARLY), assistant,
				ToolResponseMessage.builder().result(result).build(), new AssistantMessage("generated"),
				new UserMessage("describe it"));

		assertThat(policy.prepare(history, null).messages()).isEqualTo(history);
		var textOnly = new ArrayList<>(history);
		textOnly.set(2, ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("image", "generate", "caption"))).build());
		assertThat(policy.prepare(textOnly, null).checkpointUpdate()).isNotEmpty();

		var continued = new ArrayList<>(history);
		continued.addAll(List.of(new AssistantMessage("description"), new UserMessage(LATER),
				new AssistantMessage("later answer"), new UserMessage("next")));
		var compacted = policy.prepare(continued, null);
		assertThat(compacted.messages()).startsWith(history.subList(0, 4).toArray(Message[]::new));
		assertThat(compacted.messages()).extracting(Message::getText).doesNotContain(LATER).endsWith("next");
	}

	@Test
	void doesNotCountRetainedInstructionsWhenChoosingWhichTextToCompact() {
		var prompts = new ArrayList<String>();
		var policy = CheckpointContextCompaction.builder(prompt -> {
			prompts.add(prompt.getUserMessage().getText());
			return answer("short summary");
		}, 140).keepRecentTurns(1).build();
		var instructions = new SystemMessage(EARLY + EARLY);
		var image = UserMessage.builder().text("image").media(IMAGE).build();
		List<Message> history = List.of(instructions, new UserMessage("hi"), new AssistantMessage("hello"),
				image, new AssistantMessage("caption"), new UserMessage(LATER), new AssistantMessage("after"),
				new UserMessage("next"));

		var prepared = policy.prepare(history, null);
		assertThat(prompts).singleElement().asString().contains(LATER).doesNotContain(EARLY, "hello");
		assertThat(prepared.messages()).startsWith(instructions).contains(image);
		assertThat(prepared.messages()).extracting(Message::getText).doesNotContain(LATER).endsWith("next");
	}

	@Test
	void compactsAndRestoresLaterTextWhenTheFirstTurnExceedsThePromptBudget() {
		var prompts = new ArrayList<String>();
		var policy = CheckpointContextCompaction.builder(prompt -> {
			prompts.add(prompt.getUserMessage().getText());
			return answer("summary");
		}, 140).maxSummaryInputTokens(700).keepRecentTurns(1).build();
		List<Message> history = List.of(new UserMessage(EARLY + EARLY), new AssistantMessage("before"),
				new UserMessage(LATER), new AssistantMessage("after"), new UserMessage("next"));

		var prepared = policy.prepare(history, null);
		assertThat(prompts).singleElement().asString().contains(LATER, "after").doesNotContain(EARLY, "before", "next");
		assertThat(prepared.messages()).extracting(Message::getText).containsExactly(EARLY + EARLY, "before",
				"Summary of earlier conversation:\nsummary", "next");
		var record = prepared.checkpointUpdate();
		assertThat(record).containsEntry("version", 2);
		var restored = policy.prepare(history, record);
		assertThat(restored.messages()).isEqualTo(prepared.messages());
		assertThat(restored.checkpointUpdate()).isEmpty();
		assertThat(prompts).hasSize(1);

		var edited = new ArrayList<>(history);
		edited.set(0, new UserMessage("edited"));
		var restoreOnly = CheckpointContextCompaction.builder(prompt -> answer("unused"), Integer.MAX_VALUE).build();
		assertThat(restoreOnly.prepare(edited, record).messages()).isEqualTo(edited);
	}

	@Test
	void skipsOversizedTurnsTogetherWithTheirToolResultsButStopsAtPendingCalls() {
		var prompts = new ArrayList<String>();
		var policy = CheckpointContextCompaction.builder(prompt -> {
			prompts.add(prompt.getUserMessage().getText());
			return answer("summary");
		}, 140).maxSummaryInputTokens(700).keepRecentTurns(1).build();
		var call = new AssistantMessage.ToolCall("lookup", "function", "find", "{}");
		var assistant = AssistantMessage.builder().toolCalls(List.of(call)).build();
		var result = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("lookup", "find", EARLY + EARLY))).build();
		List<Message> history = List.of(new SystemMessage("instructions"), new UserMessage(EARLY + EARLY),
				new AssistantMessage("before"), new UserMessage("search"), assistant, result,
				new UserMessage(LATER), new AssistantMessage("after"), new UserMessage("follow-up"),
				new AssistantMessage("more"), new UserMessage(EARLY), new AssistantMessage("tail"),
				new UserMessage("next"));

		var pending = new ArrayList<>(history);
		pending.remove(result);
		assertThat(policy.prepare(pending, null).messages()).isEqualTo(pending);
		assertThat(prompts).isEmpty();

		var prepared = policy.prepare(history, null);
		assertThat(prompts).singleElement().asString().contains(LATER, "follow-up", "more")
			.doesNotContain(EARLY, "lookup", "search", "tail");
		assertThat(prepared.messages()).startsWith(history.subList(0, 6).toArray(Message[]::new));
		assertThat(prepared.messages()).extracting(Message::getText)
			.endsWith("Summary of earlier conversation:\nsummary", EARLY, "tail", "next");
	}

	@Test
	void retainsThePreviousSummaryWhenOnlyTheNewTurnFitsByItself() {
		var prompts = new ArrayList<String>();
		String previous = "previous decision ".repeat(60);
		var policy = CheckpointContextCompaction.builder(prompt -> {
			prompts.add(prompt.getUserMessage().getText());
			return answer(prompts.size() == 1 ? previous : "new summary");
		}, 140).maxSummaryInputTokens(700).keepRecentTurns(1).build();
		var history = new ArrayList<Message>(List.of(new UserMessage(EARLY), new AssistantMessage("before"),
				new UserMessage(LATER)));
		var first = policy.prepare(history, null);
		history.addAll(List.of(new AssistantMessage("after"), new UserMessage("next")));

		var second = policy.prepare(history, first.checkpointUpdate());
		assertThat(prompts).hasSize(2);
		assertThat(prompts.get(1)).contains(LATER).doesNotContain("previous decision", EARLY);
		assertThat(second.messages()).extracting(Message::getText).containsExactly(
				"Summary of earlier conversation:\n" + previous, "Summary of earlier conversation:\nnew summary", "next");
		assertThat(policy.prepare(history, second.checkpointUpdate()).messages()).isEqualTo(second.messages());
		assertThat(prompts).hasSize(2);
	}

	@Test
	void respectsTheInputBudgetAndStopsAtUnsettledToolsEvenInAnImageTurn() {
		var prompts = new ArrayList<String>();
		var policy = CheckpointContextCompaction.builder(prompt -> {
			prompts.add(prompt.getUserMessage().getText());
			return answer("summary");
		}, 140).maxSummaryInputTokens(700).keepRecentTurns(1).build();
		var image = UserMessage.builder().text("image").media(IMAGE).build();
		var call = new AssistantMessage.ToolCall("pending", "function", "produce", "{}");
		var pending = AssistantMessage.builder().toolCalls(List.of(call)).build();
		List<Message> incomplete = List.of(image, pending, new UserMessage(EARLY), new UserMessage("next"));
		assertThat(policy.prepare(incomplete, null).messages()).isEqualTo(incomplete);
		assertThat(prompts).isEmpty();

		List<Message> history = List.of(new UserMessage(EARLY + EARLY), new AssistantMessage("before"),
				image, new AssistantMessage("caption"), new UserMessage(LATER), new AssistantMessage("after"),
				new UserMessage("next"));
		var prepared = policy.prepare(history, null);
		assertThat(prompts).singleElement().asString().contains(LATER).doesNotContain(EARLY, "caption");
		assertThat(prepared.messages()).extracting(Message::getText).containsExactly(EARLY + EARLY, "before",
				"image", "caption", "Summary of earlier conversation:\nsummary", "next");
	}

	@Test
	void rejectsAnOlderSummaryCoveringMediaEvenWhenTheTextMatches() {
		var policy = CheckpointContextCompaction.builder(prompt -> answer("summary"), 140).keepRecentTurns(1).build();
		var saved = policy.prepare(history(), null).checkpointUpdate();
		assertThat(saved).isNotEmpty();
		var edited = new ArrayList<>(history());
		edited.set(1, AssistantMessage.builder().content("previous answer").media(List.of(IMAGE)).build());

		assertThat(policy.prepare(edited, saved).messages()).isEqualTo(edited);
	}

	@Test
	void keepsIncompleteToolExchangesAndChecksTheSummarizerInputBudget() {
		var main = CheckpointContextCompaction.builder(prompt -> {
			throw new AssertionError("The incomplete turn must not be summarized");
		}, 20).keepRecentTurns(1).build();
		var call = new AssistantMessage.ToolCall("pending", "function", "produce", "{}");
		List<Message> history = List.of(new UserMessage(EARLY),
				AssistantMessage.builder().toolCalls(List.of(call)).build(), new UserMessage("next question"));
		assertThat(main.prepare(history, null).messages()).isEqualTo(history);

		var bounded = CheckpointContextCompaction.builder(prompt -> {
			throw new AssertionError("The summary prompt is above its input budget");
		}, 20).keepRecentTurns(1).maxSummaryInputTokens(10).build();
		assertThat(bounded.prepare(history(), null).checkpointUpdate()).isEmpty();
	}

	@Test
	void letsACompactTextConversationPassTheModelInputBudget() throws Exception {
		var compaction = CheckpointContextCompaction.builder(prompt -> answer("earlier work"), 140)
			.keepRecentTurns(1).build();
		var policy = ContextWindowPolicy.builder(160).build();
		var agent = ReactAgent.builder().name(AGENT).model(prompt -> answer("done"))
			.contextWindowPolicy(policy).checkpointContextCompaction(compaction).build();

		assertThat(agent.call(history()).getText()).isEqualTo("done");
	}

	@Test
	void doesNotCommitANewRecordWhenTheModelStreamFails() throws Exception {
		var config = RunnableConfig.builder().threadId("failure").build();
		var model = new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				throw new AssertionError("Expected a stream");
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.error(new IllegalStateException("model unavailable"));
			}
		};
		var policy = CheckpointContextCompaction.builder(prompt -> answer("new summary"), 140)
			.keepRecentTurns(1).build();
		var agent = agent(model, policy);
		assertThatThrownBy(() -> agent.stream(history(), config).blockLast(TIMEOUT)).hasMessageContaining("model unavailable");
		assertThat(agent.getAndCompileGraph().getState(config).state().value(STATE_KEY)).isEmpty();
	}

	private ReactAgent agent(ChatModel model, CheckpointContextCompaction compaction) {
		return ReactAgent.builder().name(AGENT).model(model).saver(saver()).checkpointContextCompaction(compaction).build();
	}

	private FileSystemSaver saver() {
		return FileSystemSaver.builder().targetFolder(this.directory).build();
	}

	private static List<Message> history() {
		return List.of(new UserMessage(EARLY), new AssistantMessage("previous answer"), new UserMessage("next question"));
	}

	private static ChatResponse answer(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}

	private static List<String> texts(Prompt prompt) {
		return prompt.getInstructions().stream().map(Message::getText).toList();
	}

}
