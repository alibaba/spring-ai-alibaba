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
package com.alibaba.cloud.ai.graph.agent;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.InterruptableAction;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.agent.node.AgentLlmNode;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.internal.node.Node;
import com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * A pending text handoff in a sequential agent. The first draft has revision zero.
 * Each rewrite requires a new decision using the interruption shown to the reviewer.
 * <pre>{@code
 * var review = OutputReview.from(sequence.getPendingInterruption(run).orElseThrow()).orElseThrow();
 * var next = sequence.invokeAndGetOutput(Map.of(), review.revise(run, "Cite the source"));
 * // After reviewing the new draft, resume with the new review's approve(run).
 * }</pre>
 */
public record OutputReview(String agentName, String text, int revision, String interruptionId) {

	private static final String TEXT = "outputReview.text";

	private static final String REVISION = "outputReview.revision";

	private static final String DECISION = "outputReview.decision";

	/** Read a live or checkpointed request. Tool approvals are separate interruptions. */
	public static Optional<OutputReview> from(InterruptionMetadata pause) {
		return pause.metadata(TEXT).filter(String.class::isInstance).map(text -> new OutputReview(pause.node(),
				(String) text, ((Number) pause.metadata(REVISION).orElseThrow()).intValue(),
				pause.interruptionId().orElseThrow()));
	}

	/** Resume only if this exact draft is still pending on the supplied thread. */
	public RunnableConfig approve(RunnableConfig run) {
		return resume(run, null);
	}

	/** Request a new draft from the same writer without replaying earlier agents. */
	public RunnableConfig revise(RunnableConfig run, String feedback) {
		if (!StringUtils.hasText(feedback)) {
			throw new IllegalArgumentException("Revision feedback must not be blank");
		}
		return resume(run, feedback);
	}

	private RunnableConfig resume(RunnableConfig run, String feedback) {
		return RunnableConfig.builder(run.withResumeIfPending(interruptionId))
				.addMetadata(DECISION, new Decision(this, feedback)).build();
	}

	private record Decision(OutputReview review, String feedback) {
	}

	/** Check the child before any earlier stage can run. */
	public static ReactAgent validate(Agent agent) {
		if (!(agent instanceof ReactAgent writer) || !writer.supportsOutputReview()) {
			throw new IllegalArgumentException("Output review requires a text ReactAgent without tools or custom hooks");
		}
		String key = writer.getOutputKey();
		if (!StringUtils.hasText(key) || "messages".equals(key) || "input".equals(key)
				|| (writer.getOutputKeyStrategy() != null && !(writer.getOutputKeyStrategy() instanceof ReplaceStrategy))) {
			throw new IllegalArgumentException("Output review requires a dedicated replace-only output key");
		}
		return writer;
	}

	/** A decision must be checked and consumed under the same thread's execution lease. */
	public static void validateRun(CompileConfig parent, RunnableConfig run) {
		if (run.threadId().filter(StringUtils::hasText).isEmpty()) {
			throw new IllegalArgumentException("Output review requires an explicit threadId");
		}
		if (!(parent.checkpointSaver().orElse(null) instanceof ManagedCheckpointSaver saver)
				|| !saver.managedCheckpointsEnabled() || !saver.requiresExecutionLease(run)) {
			throw new IllegalArgumentException("Output review requires a managed checkpoint saver with an execution lease");
		}
	}

	/** Adapt a text writer to a single resumable node in its parent sequence. */
	public static Node node(Agent agent, int maxRevisions) throws GraphStateException {
		var writer = validate(agent);
		// The parent owns the pause. A child checkpoint must never seed a later draft.
		var config = CompileConfig.builder(writer.compileConfig).saverConfig(new SaverConfig()).build();
		var graph = writer.getGraph().compile(config);
		return new Node(writer.name(), parent -> new ReviewNode(writer, graph, maxRevisions, parent));
	}

	private record ReviewNode(ReactAgent writer, CompiledGraph graph, int maxRevisions, CompileConfig parent)
			implements AsyncNodeActionWithConfig, InterruptableAction {

		@Override
		public Optional<InterruptionMetadata> interrupt(String nodeId, OverAllState state, RunnableConfig config) {
			return interrupt(nodeId, state, config, Optional.empty());
		}

		@Override
		public Optional<InterruptionMetadata> interrupt(String nodeId, OverAllState state, RunnableConfig config,
				Optional<InterruptionMetadata> pending) {
			// Direct CompiledGraph calls may bypass SequentialAgent's entry checks.
			validateRun(parent, config);
			if (!nodeId.equals(writer.name())
					|| config.metadata(ResumableSubGraphAction.CAPTURE_WRITES).filter(Boolean.TRUE::equals).isPresent()) {
				throw new IllegalArgumentException("Output review requires a top-level SequentialAgent");
			}
			config.context().remove(DECISION);
			if (!(config.metadata(DECISION).orElse(null) instanceof Decision decision)) {
				return pending;
			}
			var feedback = config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY).orElse(null);
			if (!(feedback instanceof RunnableConfig.ResumeIfPending guard)
					|| !guard.interruptionId().equals(decision.review().interruptionId())
					|| pending.flatMap(OutputReview::from).filter(decision.review()::equals).isEmpty()) {
				throw new IllegalArgumentException("Decision does not match the pending output review");
			}
			if (decision.feedback() != null && decision.review().revision() >= maxRevisions) {
				throw new IllegalArgumentException("Revision limit reached for " + nodeId);
			}
			// Consume feedback once. A later writer or tool may also request approval.
			var metadata = config.metadata().orElseThrow();
			metadata.remove(DECISION);
			metadata.remove(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY);
			config.context().put(DECISION, decision);
			return Optional.empty();
		}

		@Override
		public CompletableFuture<Map<String, Object>> apply(OverAllState state, RunnableConfig config) {
			var decision = (Decision) config.context().remove(DECISION);
			if (decision != null && decision.feedback() == null) {
				var approved = new AssistantMessage(decision.review().text());
				return CompletableFuture.completedFuture(Map.of(writer.getOutputKey(), approved, "messages", List.of(approved)));
			}

			var inputs = new HashMap<>(state.data());
			inputs.remove(writer.getOutputKey());
			var messages = new ArrayList<Message>();
			if (writer.isIncludeContents()) {
				messages.addAll(state.<List<Message>>value("messages").orElseGet(List::of));
			}
			if (decision != null) {
				if (messages.isEmpty() && !StringUtils.hasLength(writer.instruction()) && inputs.get("input") instanceof String input) {
					messages.add(new UserMessage(input));
				}
				messages.add(new AssistantMessage(decision.review().text()));
				messages.add(new UserMessage(decision.feedback()));
			}
			inputs.put("messages", messages);
			var child = ResumableSubGraphAction.childInvocation(config, false).clearContext()
					.addMetadata(AgentLlmNode.REQUIRE_MODEL_OUTPUT, true)
					.addMetadata(RunnableConfig.AGENT_NAME_KEY, writer.name()).eventAgentName(writer.name()).build();
			int revision = decision == null ? 0 : decision.review().revision() + 1;
			return graph.stream(inputs, child).last().map(output -> pause(state, output, revision)).toFuture();
		}

		private Map<String, Object> pause(OverAllState state, NodeOutput output, int revision) {
			if (output instanceof InterruptionMetadata
					|| !(output.state().value(writer.getOutputKey()).orElse(null) instanceof AssistantMessage draft)
					|| draft.hasToolCalls() || !draft.getMedia().isEmpty() || !StringUtils.hasText(draft.getText())) {
				throw new IllegalStateException("Expected a completed text answer from " + writer.name());
			}
			// Keep unapproved text out of both the parent's output key and its message history.
			var request = InterruptionMetadata.builder(writer.name(), state).interruptionId(UUID.randomUUID().toString())
					.addMetadata(TEXT, draft.getText()).addMetadata(REVISION, revision).build();
			return new NodePause(request).withUpdates(Map.of());
		}
	}

}
