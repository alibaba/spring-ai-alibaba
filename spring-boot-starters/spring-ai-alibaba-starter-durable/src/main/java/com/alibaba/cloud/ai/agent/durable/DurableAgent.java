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
package com.alibaba.cloud.ai.agent.durable;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyResolver;
import com.alibaba.cloud.ai.graph.KeyStrategyRule;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.internal.node.Node;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import io.agentscope.durable.DurableRuntime;
import org.springframework.ai.chat.messages.Message;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

import static com.alibaba.cloud.ai.agent.durable.DurableTask.JSON;

/** A recoverable, single-Turn Graph node. Every new invocation gets an isolated session. */
public final class DurableAgent {

	private final String name;
	private final String namespace;
	private final String definition;
	private final String taskKey;
	private final String outputKey;
	private final String invocationKey;
	private final String workflowKey;
	private final DurableGateway gateway;
	private final Function<OverAllState, JsonNode> input;
	private final Function<JsonNode, Object> output;
	private final Duration observeFor;
	private final boolean cancelWithParent;

	private DurableAgent(Builder builder) {
		this.gateway = Objects.requireNonNull(builder.gateway, "gateway");
		this.definition = required(builder.definition, "definition");
		this.name = builder.name == null ? this.definition : required(builder.name, "name");
		this.namespace = required(builder.namespace, "namespace");
		this.taskKey = builder.taskKey == null ? this.name + "Task" : required(builder.taskKey, "task key");
		this.outputKey = required(builder.outputKey, "output key");
		this.invocationKey = builder.invocationKey;
		this.workflowKey = builder.workflowKey;
		this.observeFor = Objects.requireNonNull(builder.observeFor);
		this.input = Objects.requireNonNull(builder.input);
		this.output = Objects.requireNonNull(builder.output);
		this.cancelWithParent = builder.cancelWithParent;
		if (this.observeFor.isNegative() || this.outputKey.equals(this.taskKey)
				|| this.taskKey.equals(NodePause.RESULT_KEY) || this.outputKey.equals(NodePause.RESULT_KEY)) {
			throw new IllegalArgumentException("Invalid observation duration or conflicting graph keys");
		}
	}

	public static Builder builder() {
		return new Builder();
	}

	public Node asNode() {
		return new Node(this.name, new Node.ActionFactory() {

			@Override
			public AsyncNodeActionWithConfig apply(CompileConfig compile) {
				return (state, config) -> Mono.fromCallable(() -> admit(state, config))
					.subscribeOn(Schedulers.boundedElastic())
					.flatMap(task -> task.applied() ? Mono.just(Map.<String, Object>of())
							: observe(task, state, System.nanoTime())).toFuture();
			}

			@Override
			public void validateConfiguration(CompileConfig compile, Map<String, KeyStrategy> strategies) {
				validateConfiguration(compile, strategies, List.of());
			}

			@Override
			public void validateConfiguration(CompileConfig compile, Map<String, KeyStrategy> strategies,
					List<KeyStrategyRule> rules) {
				if (compile.checkpointSaver().isEmpty() || !compile.taskCheckpoints()) {
					throw new IllegalStateException("Durable nodes require a checkpoint saver and taskCheckpoints(true)");
				}
				if (!compile.checkpointSaver().orElseThrow().supportsIndependentResume()) {
					throw new IllegalStateException("Use the enclosing runtime's delegation executor for child Turns");
				}
				validateTaskStrategy(strategies, rules);
				if (compile.untrackedCheckpointKeys().contains(taskKey)
						|| compile.untrackedCheckpointKeys().contains(outputKey)) {
					throw new IllegalStateException("Persist the output and use a replace-only Durable task channel");
				}
			}
		});
	}

	private void validateTaskStrategy(Map<String, KeyStrategy> strategies, List<KeyStrategyRule> rules) {
		var strategy = KeyStrategyResolver.resolve(strategies, rules, this.taskKey);
		if (strategy != null && !(strategy instanceof ReplaceStrategy)) {
			throw new IllegalStateException("Use a replace-only Durable task channel");
		}
	}

	private DurableTask admit(OverAllState state, RunnableConfig config) {
		// An invocation can supply additional strategies after compilation.
		validateTaskStrategy(state.keyStrategies(), state.keyStrategyRules());
		String parent = required(config.threadId().orElse(null), "parent thread ID");
		String invocation = this.invocationKey == null ? config.taskId().orElseThrow()
				: required(state.value(this.invocationKey, String.class).orElse(null), this.invocationKey);
		String workflow = this.workflowKey == null ? parent
				: required(state.value(this.workflowKey, String.class).orElse(null), this.workflowKey);
		String request = digest(List.of(this.namespace, workflow, this.name, invocation));
		var input = Objects.requireNonNull(this.input.apply(state), "Durable input");
		String inputDigest = digest(input);
		var saved = task(state);
		if (saved.isPresent() && saved.get().requestId().equals(request)) {
			var previous = saved.get();
			if (!this.namespace.equals(previous.namespace()) || !request.equals(previous.sessionId())
					|| !previous.inputDigest().equals(inputDigest) || !previous.definition().equals(this.definition)) {
				throw new DurableGateway.Failure("CONFLICT", "Input or definition changed for " + request, null);
			}
			return previous;
		}
		var session = Map.of("namespace", this.namespace, "sessionId", request);
		var create = JSON.createObjectNode().put("definition", this.definition).putNull("metadata");
		create.set("session", JSON.valueToTree(session));
		var created = this.gateway.invoke("createSession", create);
		if (!created.path("key").equals(create.get("session"))) {
			throw new DurableGateway.Failure("CONFLICT", "Unexpected Durable session", null);
		}
		String thread = created.path("primaryThreadId").asString();
		var receipt = this.gateway.invoke("submit", JSON.valueToTree(Map.of("session", session, "threadId", thread,
				"requestId", request, "input", input)));
		if (!request.equals(receipt.path("requestId").asString())) {
			throw new DurableGateway.Failure("CONFLICT", "Unexpected Durable request ID", null);
		}
		var task = new DurableTask(this.namespace, request, thread, this.definition, request, inputDigest,
				receipt.path("turnId").asString(), DurableTask.Status.QUEUED, 0, false);
		task.check(receipt);
		return task;
	}

	private Mono<Map<String, Object>> observe(DurableTask task, OverAllState state, long start) {
		return Mono.fromCallable(() -> task.progress(this.gateway).get("turn")).subscribeOn(Schedulers.boundedElastic())
				.flatMap(turn -> {
					var current = task.observe(turn);
					switch (current.status()) {
						case SUCCEEDED -> {
							Object result = Objects.requireNonNull(this.output.apply(turn.get("output")), "Durable output");
							return Mono.just(Map.of(this.taskKey, current.markApplied().encode(), this.outputKey, result));
						}
						case CONVERTED, FAILED, CANCELLED -> throw new TaskFailure(current, turn.path("error").asString(""));
						case QUEUED, RUNNING -> {
							long remaining = this.observeFor.toNanos() - (System.nanoTime() - start);
							if (remaining > 0) {
								return Mono.delay(Duration.ofNanos(Math.min(remaining, 100_000_000L)))
										.flatMap(ignored -> observe(current, state, start));
							}
						}
						default -> { }
					}
					var pause = InterruptionMetadata.builder(this.name, state)
							.interruptionId(interruptionId(current)).addMetadata(this.taskKey, current.encode()).build();
					return Mono.just(new NodePause(pause).withUpdates(Map.of(this.taskKey, current.encode())));
				});
	}

	public Optional<DurableTask> task(OverAllState state) {
		return DurableTask.read(state, this.taskKey);
	}

	String interruptionId(DurableTask task) {
		return "durable-" + digest(List.of(this.name, task.requestId(), task.turnId(), task.revision()));
	}

	Optional<DurableTask> pending(InterruptionMetadata pause) {
		return pendingTasks(pause).findFirst();
	}

	Stream<DurableTask> pendingTasks(InterruptionMetadata pause) {
		// A parallel interruption copies its first child's metadata. Visit the
		// individual pauses so a matching task is neither missed nor queried twice.
		if (!pause.pendingInterruptions().isEmpty()) {
			return pause.pendingInterruptions().stream().flatMap(this::pendingTasks);
		}
		return pause.metadata(this.taskKey).map(value -> JSON.readValue((String) value, DurableTask.class))
				.filter(task -> this.namespace.equals(task.namespace()) && this.definition.equals(task.definition()))
				.filter(task -> pause.interruptionId().filter(interruptionId(task)::equals).isPresent()).stream();
	}

	public DurableTask refresh(DurableTask task) {
		return task.observe(task.progress(this.gateway).get("turn"));
	}

	/** Only explicit parent cancellation can propagate. Unsubscribing never calls this method. */
	public Optional<JsonNode> cancelChild(InterruptionMetadata pause, String commandId) {
		return this.cancelWithParent ? pending(pause).map(task -> task.cancel(this.gateway, commandId)) : Optional.empty();
	}

	private static String required(String value, String field) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException("Missing " + field);
		}
		return value;
	}

	private static String digest(Object components) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(components)));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	public static final class TaskFailure extends RuntimeException {

		private final DurableTask task;

		TaskFailure(DurableTask task, String message) {
			super("Durable Turn " + task.turnId() + " " + task.status() + " " + message);
			this.task = task;
		}

		public DurableTask task() {
			return this.task;
		}
	}

	public static final class Builder {

		private String name;
		private String namespace = "graph";
		private String definition;
		private String taskKey;
		private String outputKey = "output";
		private String invocationKey;
		private String workflowKey;
		private DurableGateway gateway;
		private Function<OverAllState, JsonNode> input = state -> {
			var value = state.value("input").orElseThrow(() -> new IllegalArgumentException("Missing input"));
			String text = value instanceof Message message ? message.getText() : (String) value;
			return JSON.valueToTree(Map.of("schemaVersion", "1", "content", List.of(Map.of("type", "text", "text", text))));
		};
		private Function<JsonNode, Object> output = value -> JSON.convertValue(value, Object.class);
		private Duration observeFor = Duration.ZERO;
		private boolean cancelWithParent;

		public Builder name(String name) {
			this.name = name;
			return this;
		}

		public Builder namespace(String namespace) {
			this.namespace = namespace;
			return this;
		}

		public Builder definition(String definition) {
			this.definition = definition;
			return this;
		}

		public Builder taskKey(String taskKey) {
			this.taskKey = taskKey;
			return this;
		}

		public Builder outputKey(String outputKey) {
			this.outputKey = outputKey;
			return this;
		}

		/** Explicitly share an operation across forks by using an immutable business workflow ID. */
		public Builder workflowKey(String workflowKey) {
			this.workflowKey = workflowKey;
			return this;
		}

		public Builder invocationKey(String invocationKey) {
			this.invocationKey = invocationKey;
			return this;
		}

		public Builder gateway(DurableGateway gateway) {
			this.gateway = gateway;
			return this;
		}

		public Builder input(Function<OverAllState, JsonNode> input) {
			this.input = input;
			return this;
		}

		public Builder output(Function<JsonNode, Object> output) {
			this.output = output;
			return this;
		}

		public Builder observeFor(Duration observeFor) {
			this.observeFor = observeFor;
			return this;
		}

		public Builder cancelWithParent(boolean cancelWithParent) {
			this.cancelWithParent = cancelWithParent;
			return this;
		}

		public Builder runtime(DurableRuntime runtime) {
			return gateway(new EmbeddedDurable(runtime));
		}

		public DurableAgent build() {
			return new DurableAgent(this);
		}
	}
}
