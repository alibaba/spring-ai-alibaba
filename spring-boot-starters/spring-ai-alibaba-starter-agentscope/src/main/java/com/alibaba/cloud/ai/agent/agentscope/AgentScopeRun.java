/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.agent.agentscope;

import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.KeyStrategyResolver;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.streaming.ModelEvents;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.RunEventContext;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolResultDataDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolExecutionContext;
import org.reactivestreams.Publisher;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.util.ReflectionUtils;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.BinaryOperator;

/** Per-invocation bridge. No mutable event, history or tool state lives on the shared agent. */
final class AgentScopeRun {

	// AgentRun.outcome() was added in 2.1. Keep the starter binary compatible with 2.0.
	private static final Method OUTCOME = ReflectionUtils.findMethod(AgentRun.class, "outcome");

	private final AgentScopeAgent.NativeAgent agent;
	private final String name;
	private final String node;
	private final OverAllState state;
	private final RunnableConfig config;
	private final boolean embedded;
	private final boolean reasoning;
	private final boolean publish;
	private final String outputKey;
	private final BiFunction<Msg, AssistantMessage, Object> output;
	private final RunEventContext events;
	private final AgentScopeToolState tools;
	private final List<Message> updates = new ArrayList<>();
	private final Map<String, StringBuilder> arguments = new HashMap<>();
	private final Map<String, List<ContentBlock>> results = new HashMap<>();
	private final List<AssistantMessage.ToolCall> calls = new ArrayList<>();
	private boolean needsParsedArguments;
	private ModelCallEndEvent pendingCompletion;
	private ModelEvents model;
	private Msg result;

	AgentScopeRun(AgentScopeAgent.NativeAgent agent, String name, String node, OverAllState state,
			RunnableConfig config, boolean embedded, boolean reasoning, boolean publish, String outputKey,
			BiFunction<Msg, AssistantMessage, Object> output, Map<String, BinaryOperator<Object>> reducers) {
		this.agent = agent;
		this.name = name;
		this.node = node;
		this.state = state;
		this.config = config;
		this.embedded = embedded;
		this.reasoning = reasoning;
		this.publish = publish;
		this.outputKey = outputKey;
		this.output = output;
		this.events = config.eventContext().map(scope -> embedded
				? scope.child(RunEvent.ScopeKind.AGENT, name) : scope).orElse(null);
		this.tools = new AgentScopeToolState(state,
				events != null && embedded ? config.withEventContext(events) : config, outputKey, reducers);
	}

	Flux<GraphResponse<NodeOutput>> stream(List<Msg> messages, String user, String thread, String namespace) {
		String session = thread == null ? "saa-run-" + UUID.randomUUID()
				: AgentScopeAgent.sessionId(thread, namespace);
		String userId = StringUtils.hasText(user) ? user : "saa-anonymous-" + UUID.randomUUID();
		RuntimeContext context = RuntimeContext.builder().userId(userId).sessionId(session)
				.toolExecutionContext(ToolExecutionContext.builder().addStore(tools).build()).build();
		Flux<GraphResponse<NodeOutput>> flux = Flux.defer(() -> {
			var run = agent.prepare().apply(messages, context);
			return run.stream().doOnCancel(run::cancel).concatMap(event -> dispatch(event, context), 1)
					.concatWith(Flux.defer(() -> outcome(run).flatMapMany(status -> finish(status, context))));
		});
		if (thread == null) {
			// A graph can return or cancel as soon as it sees done, before Reactor's onComplete.
			var released = new AtomicBoolean();
			Runnable release = () -> {
				if (released.compareAndSet(false, true)) {
					agent.delegate().clearStateCache(context);
					var store = agent.delegate().getStateStore();
					if (store != null) {
						store.delete(context.getUserId(), session);
					}
				}
			};
			flux = flux.doOnNext(response -> {
				if (response.isDone()) {
					release.run();
				}
			}).doOnTerminate(release).doFinally(signal -> release.run());
		}
		if (events != null && embedded) {
			var lifecycle = new RunEvent.Lifecycle(config.threadId().orElse(null), config.checkPointId().orElse(null), null);
			flux = flux.doFirst(() -> events.emit(RunEvent.Type.RUN_STARTED, lifecycle))
					.doOnError(error -> events.emit(RunEvent.Type.RUN_FAILED, RunEventContext.failure(error)))
					.doOnCancel(() -> events.emit(RunEvent.Type.RUN_CANCELLED, lifecycle))
					.doFinally(signal -> events.close());
		}
		return flux;
	}

	private Publisher<GraphResponse<NodeOutput>> dispatch(AgentEvent event, RuntimeContext context) {
		// The native assistant message is committed after ModelCallEnd. Resolve
		// parsed inputs at the next tool/turn boundary, before publishing any result.
		if (pendingCompletion != null && (event instanceof ToolResultEndEvent
				|| event instanceof AgentResultEvent || event instanceof ModelCallStartEvent)) {
			var completion = pendingCompletion;
			pendingCompletion = null;
			var history = nativeHistory(context);
			var ids = calls.stream().map(AssistantMessage.ToolCall::id).toList();
			for (int i = history.size() - 1; i >= 0; i--) {
				var candidate = history.get(i);
				if (matches(candidate, ids)) {
					var parsed = AgentScopeMessageUtils.toAssistantMessage(candidate).getToolCalls();
					return completeCalls(completion, parsed).flux().concatWith(Mono.defer(() -> handleEvent(event)));
				}
			}
			return Flux.error(new IllegalStateException(name + " missing native tool inputs for " + ids));
		}
		return handleEvent(event);
	}

	private Mono<GraphResponse<NodeOutput>> handleEvent(AgentEvent event) {
		if (event instanceof AgentResultEvent terminal) {
			if (result != null || terminal.getResult() == null) {
				throw new IllegalStateException(name + " invalid AgentResultEvent");
			}
			result = terminal.getResult();
		}
		else if (event instanceof ModelCallStartEvent) {
			tools.finishRound();
		}
		else if (event instanceof TextBlockDeltaEvent text) {
			return model(new AssistantMessage(text.getDelta()), false);
		}
		else if (event instanceof ThinkingBlockDeltaEvent thinking && reasoning) {
			return model(AssistantMessage.builder().reasoning(ReasoningPart.of(thinking.getDelta())).build(), false);
		}
		else if (event instanceof ToolCallDeltaEvent delta) {
			arguments.computeIfAbsent(delta.getToolCallId(), key -> new StringBuilder()).append(delta.getDelta());
		}
		else if (event instanceof ToolCallEndEvent end) {
			var raw = arguments.remove(end.getToolCallId());
			needsParsedArguments |= raw == null || raw.isEmpty();
			String args = raw == null ? "" : raw.toString();
			AgentScopeMessageUtils.arguments(end.getToolCallId(), args);
			calls.add(new AssistantMessage.ToolCall(end.getToolCallId(), "function", end.getToolCallName(), args));
		}
		else if (event instanceof ToolResultTextDeltaEvent text) {
			results.computeIfAbsent(text.getToolCallId(), key -> new ArrayList<>())
					.add(TextBlock.builder().text(text.getDelta()).build());
		}
		else if (event instanceof ToolResultDataDeltaEvent data) {
			results.computeIfAbsent(data.getToolCallId(), key -> new ArrayList<>()).add(data.getData());
		}
		else if (event instanceof ToolResultEndEvent end) {
			var content = results.remove(end.getToolCallId());
			var block = new ToolResultBlock(end.getToolCallId(), end.getToolCallName(),
					content == null ? List.of() : content, Map.of(), end.getState());
			var message = AgentScopeMessageUtils.toToolResponseMessage(Msg.builder()
					.role(MsgRole.TOOL).name("tool").content(block).build());
			if (reasoning) {
				updates.add(message);
			}
			return Mono.just(response(message, OutputType.AGENT_TOOL_FINISHED));
		}
		else if (!calls.isEmpty() && event instanceof ModelCallEndEvent end) {
			if (needsParsedArguments) {
				pendingCompletion = end;
				return Mono.empty();
			}
			return completeCalls(end, calls);
		}
		return Mono.empty();
	}

	private Mono<GraphResponse<NodeOutput>> completeCalls(ModelCallEndEvent end, List<AssistantMessage.ToolCall> resolved) {
		var message = AssistantMessage.builder().toolCalls(List.copyOf(resolved))
				.properties(Map.of("messageId", end.getReplyId())).build();
		calls.clear();
		needsParsedArguments = false;
		if (reasoning) {
			updates.add(message);
		}
		return model(message, true);
	}

	private Mono<GraphResponse<NodeOutput>> model(AssistantMessage message, boolean last) {
		var response = response(message, last ? OutputType.AGENT_MODEL_FINISHED : OutputType.AGENT_MODEL_STREAMING);
		if (events == null || !events.enabled(RunEvent.Channel.MESSAGES)) {
			return Mono.just(response);
		}
		if (model == null) {
			model = new ModelEvents(events);
		}
		Mono<Void> observed = last ? model.completedAsync(message, null) : model.chunk(message);
		if (last) {
			model = null;
		}
		return observed.thenReturn(response);
	}

	private GraphResponse<NodeOutput> response(Message message, OutputType type) {
		return GraphResponse.of(new StreamingOutput<>(message, node, name, state, type));
	}

	private List<Msg> nativeHistory(RuntimeContext context) {
		var state = context.getAgentState();
		if (state == null) {
			state = agent.delegate().getAgentState(context);
		}
		return state == null ? List.of() : state.getContext();
	}

	private static boolean matches(Msg candidate, List<String> ids) {
		return candidate.getRole() == MsgRole.ASSISTANT && ids.equals(candidate.getContentBlocks(ToolUseBlock.class)
				.stream().map(ToolUseBlock::getId).toList());
	}

	// Match only this run's observed calls, never append the native transcript.
	private void reconcileToolCalls(RuntimeContext context) {
		var history = nativeHistory(context);
		int cursor = history.size();
		for (int i = updates.size() - 1; i >= 0; i--) {
			if (!(updates.get(i) instanceof AssistantMessage request)) {
				continue;
			}
			var ids = request.getToolCalls().stream().map(AssistantMessage.ToolCall::id).toList();
			while (cursor > 0) {
				Msg candidate = history.get(--cursor);
				if (matches(candidate, ids)) {
					updates.set(i, AgentScopeMessageUtils.toAssistantMessage(candidate));
					break;
				}
			}
		}
		var expected = updates.stream().filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
				.flatMap(message -> message.getToolCalls().stream()).map(AssistantMessage.ToolCall::id).sorted().toList();
		var actual = updates.stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
				.flatMap(message -> message.getResponses().stream()).map(ToolResponseMessage.ToolResponse::id).sorted().toList();
		if (!expected.equals(actual)) {
			throw new IllegalStateException(name + " unmatched tool calls " + expected + " and results " + actual);
		}
	}

	private Mono<String> outcome(AgentRun<?> run) {
		if (result == null) {
			return Mono.error(new IllegalStateException(name + " missing AgentResultEvent for run " + run.runId()));
		}
		if (OUTCOME == null) {
			return Mono.just("COMPLETED");
		}
		Mono<?> outcome = (Mono<?>) ReflectionUtils.invokeMethod(OUTCOME, run);
		return outcome.map(value -> {
			Method status = ReflectionUtils.findMethod(value.getClass(), "status");
			return String.valueOf(ReflectionUtils.invokeMethod(status, value));
		}).switchIfEmpty(Mono.error(new IllegalStateException(name + " missing run outcome")));
	}

	private Flux<GraphResponse<NodeOutput>> finish(String status, RuntimeContext context) {
		String reason = result.getGenerateReason() == null ? "MODEL_STOP" : result.getGenerateReason().name();
		if ("CANCELLED".equals(status) || "INTERRUPTED".equals(status) || "INTERRUPTED".equals(reason)) {
			return Flux.error(new CancellationException(name + " " + reason));
		}
		if ("FAILED".equals(status)) {
			return Flux.error(new IllegalStateException(name + " failed: " + reason));
		}
		if ("SUSPENDED".equals(status) || switch (reason) {
			case "TOOL_SUSPENDED", "PERMISSION_ASKING", "HOST_PAUSED", "REASONING_STOP_REQUESTED",
					"ACTING_STOP_REQUESTED", "MIDDLEWARE_STOP_REQUESTED" -> true;
			default -> false;
		}) {
			var paused = InterruptionMetadata.builder(node, state).addMetadata("reason", reason)
					.addMetadata("agentResult", AgentScopeMessageUtils.toMessage(result)).build();
			if (events != null && embedded) {
				events.emit(RunEvent.Type.RUN_PAUSED, new RunEvent.Paused(paused, config.checkPointId().orElse(null)));
			}
			return Flux.just(GraphResponse.done(paused));
		}
		if (!"COMPLETED".equals(status) || !List.of("MODEL_STOP", "STRUCTURED_OUTPUT", "TOOL_RETURN_DIRECT").contains(reason)) {
			return Flux.error(new IllegalStateException(name + " incomplete result: " + status + " " + reason));
		}
		if (result.getRole() != MsgRole.ASSISTANT) {
			return Flux.error(new IllegalStateException(name + " expected assistant result, got " + result.getRole()));
		}
		AssistantMessage message = AgentScopeMessageUtils.toAssistantMessage(result);
		Map<String, Object> delta = tools.finishRound();
		if (outputKey != null) {
			delta.put(outputKey, output.apply(result, message));
		}
		if (publish) {
			if (!updates.isEmpty()) {
				reconcileToolCalls(context);
			}
			updates.add(message);
			// A replacing parent graph needs the original history, without rendered instructions.
			var strategy = KeyStrategyResolver.resolve(state.keyStrategies(), state.keyStrategyRules(), "messages");
			if (!(strategy instanceof AppendStrategy)) {
				updates.addAll(0, AgentScopeInput.history(state, name));
			}
			delta.put("messages", List.copyOf(updates));
		}
		return model(message, true).flux().concatWith(Mono.fromSupplier(() -> {
			if (embedded && events != null) {
				events.completed(delta);
			}
			return GraphResponse.done(delta);
		}));
	}
}
