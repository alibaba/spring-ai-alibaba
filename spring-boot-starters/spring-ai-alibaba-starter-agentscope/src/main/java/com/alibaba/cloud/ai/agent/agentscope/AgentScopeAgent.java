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

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodeActionWithConfig;
import com.alibaba.cloud.ai.graph.agent.BaseAgent;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.internal.node.Node;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.util.JsonHelper;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.BinaryOperator;
import java.util.function.Function;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig.node_async;

/** A native AgentScope agent embedded in a graph, or invoked through a single-node graph. */
public class AgentScopeAgent extends BaseAgent implements AutoCloseable {

	private static final JsonHelper JSON = new JsonHelper();
	private static final String AGENT_NODE_ID = "agent";

	private final NativeAgent nativeAgent;
	private final ReActAgent ownedAgent;
	private final StateSerializer stateSerializer;
	private final AgentScopeInput input;
	private final boolean agentManagedHistory;
	private final String defaultSessionId;
	private final String namespace;
	private final boolean publishMessages;
	private final Map<String, BinaryOperator<Object>> reducers;
	private final Function<Msg, ?> outputMapper;

	private AgentScopeAgent(AgentScopeAgentBuilder builder) {
		super(builder.name != null ? builder.name : "AgentScopeAgent",
				builder.description != null ? builder.description : "",
				builder.includeContents, builder.returnReasoningContents, builder.outputKey,
				builder.outputKeyStrategy != null ? builder.outputKeyStrategy : KeyStrategy.REPLACE);
		// The outer graph or native agent owns history. A second default MemorySaver here
		// would replay inputs and bind all anonymous callers to the same graph thread.
		this.compileConfig = CompileConfig.builder().saverConfig(SaverConfig.builder().build()).build();
		this.stateSerializer = builder.stateSerializer != null
				? builder.stateSerializer : new SpringAIJacksonStateSerializer(OverAllState::new);
		this.input = new AgentScopeInput(name, builder.inputKey, builder.inputMapper, builder.instruction);
		Assert.isTrue(builder.inputKey == null || builder.inputMapper == null, "Choose inputKey or inputMapper");
		Assert.isTrue(builder.outputType == null || builder.outputMapper == null, "Choose outputType or outputMapper");
		this.agentManagedHistory = builder.agentManagedHistory;
		this.defaultSessionId = builder.defaultSessionId;
		this.namespace = builder.namespace == null ? name : builder.namespace;
		Assert.hasText(namespace, "session namespace is required");
		this.publishMessages = builder.publishMessages;
		this.outputType = builder.outputType;
		this.outputMapper = builder.outputMapper;
		this.reducers = Map.copyOf(builder.reducers);
		if (!hasOutputKey() && (!publishMessages || outputType != null || outputMapper != null)) {
			throw new IllegalArgumentException(name + " requires a separate outputKey");
		}
		this.ownedAgent = builder.reactAgentBuilder == null ? null : builder.reactAgentBuilder.build();
		Agent agent = ownedAgent == null ? builder.agent : ownedAgent;
		this.nativeAgent = agent instanceof ReActAgent react
				? new NativeAgent(react::prepareRun, react)
				: HarnessSupport.adapt(agent);
	}

	record NativeAgent(BiFunction<List<Msg>, RuntimeContext, AgentRun<AgentEvent>> prepare,
			ReActAgent delegate) {
	}

	// Keep the optional harness dependency out of the ReAct-only class loading path.
	private static final class HarnessSupport {
		static NativeAgent adapt(Agent agent) {
			if (agent instanceof HarnessAgent harness) {
				return new NativeAgent(harness::prepareRun, harness.getDelegate());
			}
			throw new IllegalArgumentException("Expected a ReActAgent or HarnessAgent");
		}
	}

	/** Resolve the 2.x session address for offline migration and state inspection. */
	public static String sessionId(String threadId, String namespace) {
		Assert.hasText(threadId, "threadId is required");
		Assert.hasText(namespace, "session namespace is required");
		var encoder = Base64.getUrlEncoder().withoutPadding();
		return "saa-" + encoder.encodeToString(threadId.getBytes(StandardCharsets.UTF_8)) + "."
				+ encoder.encodeToString(namespace.getBytes(StandardCharsets.UTF_8));
	}

	/** Wrap an existing ReActAgent or HarnessAgent. Its owner remains responsible for closing it. */
	public static AgentScopeAgentBuilder from(Agent agent) {
		return new AgentScopeAgentBuilder(Objects.requireNonNull(agent), null).name(agent.getName());
	}

	/** Build one reusable ReActAgent. Close the wrapper when the application shuts down. */
	public static AgentScopeAgentBuilder fromBuilder(ReActAgent.Builder builder) {
		return new AgentScopeAgentBuilder(null, Objects.requireNonNull(builder));
	}

	@Override
	public void close() {
		if (ownedAgent != null) {
			ownedAgent.close();
		}
	}

	/**
	 * Call the agent with the given message and return the assistant response.
	 */
	public AssistantMessage call(String message) throws GraphRunnerException {
		return call(message, null);
	}

	/**
	 * Call the agent with the given message and config.
	 */
	public AssistantMessage call(String message, RunnableConfig config) throws GraphRunnerException {
		return doMessageInvoke(
				Map.of("messages", List.of(UserMessage.builder().text(message).build()), "input", message),
				config);
	}

	/**
	 * Call the agent with the given messages and return the assistant response.
	 */
	public AssistantMessage call(List<Message> messages) throws GraphRunnerException {
		return doMessageInvoke(messages, null);
	}

	/**
	 * Call the agent with the given messages and config.
	 */
	public AssistantMessage call(List<Message> messages, RunnableConfig config) throws GraphRunnerException {
		return doMessageInvoke(messages, config);
	}

	/**
	 * Call the agent with the given inputs map.
	 */
	public AssistantMessage call(Map<String, Object> inputs) throws GraphRunnerException {
		return doMessageInvoke(inputs, null);
	}

	/**
	 * Call the agent with the given inputs map and config.
	 */
	public AssistantMessage call(Map<String, Object> inputs, RunnableConfig config) throws GraphRunnerException {
		return doMessageInvoke(inputs, config);
	}

	@SuppressWarnings("unchecked")
	private AssistantMessage doMessageInvoke(Object input, RunnableConfig config) throws GraphRunnerException {
		Map<String, Object> inputs = input instanceof Map
				? (Map<String, Object>) input
				: buildMessageInput(input);
		// Consume the same terminal event as outputKey, even if parent history is disabled.
		var output = getAndCompileGraph().stream(inputs, buildNonStreamConfig(config))
				.filter(item -> item instanceof InterruptionMetadata || item instanceof StreamingOutput<?> stream
						&& stream.getOutputType() == OutputType.AGENT_MODEL_FINISHED)
				.blockLast();
		if (output instanceof InterruptionMetadata interruption) {
			throw new GraphRunnerException(name + " suspended: " + interruption.metadata("reason").orElse("unknown"));
		}
		if (output instanceof StreamingOutput<?> stream && stream.message() instanceof AssistantMessage answer) {
			return answer;
		}
		throw new GraphRunnerException(name + " returned no assistant response");
	}

	@Override
	public Node asNode(boolean includeContents, boolean returnReasoningContents) {
		return new Node(name, config -> node_async(action(true, includeContents, returnReasoningContents)));
	}

	@Override
	protected StateGraph initGraph() throws GraphStateException {
		var graph = new StateGraph(name, () -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("messages", new MessageIdStrategy());
			if (hasOutputKey()) {
				strategies.put(outputKey, outputKeyStrategy);
			}
			return strategies;
		}, stateSerializer);
		graph.addNode(AGENT_NODE_ID, node_async(action(false, includeContents, returnReasoningContents)));
		graph.addEdge(START, AGENT_NODE_ID);
		graph.addEdge(AGENT_NODE_ID, END);
		return graph;
	}

	private boolean hasOutputKey() {
		return StringUtils.hasText(outputKey) && !"messages".equals(outputKey);
	}

	private NodeActionWithConfig action(boolean embedded, boolean history, boolean reasoning) {
		return (state, config) -> {
			String user = config.metadata("userId").filter(String.class::isInstance).map(String.class::cast).orElse(null);
			String thread = config.threadId().orElse(defaultSessionId);
			boolean continuous = agentManagedHistory && StringUtils.hasText(user) && StringUtils.hasText(thread);
			var messages = input.resolve(state, history && !continuous);
			String key = hasOutputKey() ? outputKey : null;
			var run = new AgentScopeRun(nativeAgent, name, embedded ? name : AGENT_NODE_ID, state, config,
					embedded, reasoning, publishMessages, key, this::output, reducers);
			return Map.of(key == null ? "messages" : key,
					run.stream(messages, user, continuous ? thread : null, namespace));
		};
	}

	private Object output(Msg msg, AssistantMessage message) {
		if (outputMapper != null) {
			return Objects.requireNonNull(outputMapper.apply(msg), name + " output mapper returned null");
		}
		if (outputType == null || outputType == AssistantMessage.class || outputType == Message.class) {
			return message;
		}
		if (outputType == String.class) {
			return Objects.requireNonNull(message.getText(), name + " returned no text");
		}
		try {
			return Objects.requireNonNull(msg.hasStructuredData() ? msg.getStructuredData(outputType)
					: JSON.fromJson(message.getText(), outputType));
		}
		catch (RuntimeException ex) {
			throw new IllegalArgumentException(name + " invalid " + outputKey + " for " + outputType.getName(), ex);
		}
	}

	public static final class AgentScopeAgentBuilder {

		private final Agent agent;
		private final ReActAgent.Builder reactAgentBuilder;
		private final Map<String, BinaryOperator<Object>> reducers = new HashMap<>();
		private boolean agentManagedHistory;
		private String defaultSessionId;
		private String namespace;
		private String inputKey;
		private Function<OverAllState, List<Message>> inputMapper;
		private boolean publishMessages = true;
		private Class<?> outputType;
		private Function<Msg, ?> outputMapper;
		private String name;
		private String description;
		private String instruction;
		private boolean includeContents = true;
		private boolean returnReasoningContents = false;
		private String outputKey;
		private KeyStrategy outputKeyStrategy = KeyStrategy.REPLACE;
		private StateSerializer stateSerializer;


		private AgentScopeAgentBuilder(Agent agent, ReActAgent.Builder builder) {
			this.agent = agent;
			this.reactAgentBuilder = builder;
		}

		/** Configure a 2.x store on a builder-owned agent and enable native history. */
		public AgentScopeAgentBuilder session(AgentStateStore store) {
			if (reactAgentBuilder == null) {
				throw new IllegalStateException("Configure the stateStore before building the native agent");
			}
			reactAgentBuilder.stateStore(Objects.requireNonNull(store));
			return agentManagedHistory(true);
		}

		public AgentScopeAgentBuilder agentManagedHistory(boolean enabled) {
			this.agentManagedHistory = enabled;
			return this;
		}

		public AgentScopeAgentBuilder sessionNamespace(String namespace) {
			this.namespace = Objects.requireNonNull(namespace);
			return this;
		}

		public AgentScopeAgentBuilder inputKey(String key) {
			this.inputKey = Objects.requireNonNull(key);
			return this;
		}

		public AgentScopeAgentBuilder inputMapper(Function<OverAllState, List<Message>> mapper) {
			this.inputMapper = Objects.requireNonNull(mapper);
			return this;
		}

		public AgentScopeAgentBuilder outputType(Class<?> type) {
			this.outputType = Objects.requireNonNull(type);
			return this;
		}

		public AgentScopeAgentBuilder outputMapper(Function<Msg, ?> mapper) {
			this.outputMapper = Objects.requireNonNull(mapper);
			return this;
		}

		/** Control whether the node appends its new messages to graph state. */
		public AgentScopeAgentBuilder publishMessages(boolean enabled) {
			this.publishMessages = enabled;
			return this;
		}

		public AgentScopeAgentBuilder toolReducer(String key, BinaryOperator<Object> reducer) {
			reducers.put(key, reducer);
			return this;
		}

		/**
		 * Set the default session id used when {@link RunnableConfig#threadId()} is empty.
		 */
		public AgentScopeAgentBuilder defaultSessionId(String defaultSessionId) {
			this.defaultSessionId = defaultSessionId;
			return this;
		}

		/**
		 * Set the instruction (optionally a template with placeholders like {@code {input}}).
		 * Rendered with state before being passed to the ReActAgent.
		 */
		public AgentScopeAgentBuilder instruction(String instruction) {
			this.instruction = instruction;
			return this;
		}

		public AgentScopeAgentBuilder name(String name) {
			this.name = name;
			return this;
		}

		public AgentScopeAgentBuilder description(String description) {
			this.description = description;
			return this;
		}

		public AgentScopeAgentBuilder includeContents(boolean includeContents) {
			this.includeContents = includeContents;
			return this;
		}

		public AgentScopeAgentBuilder returnReasoningContents(boolean returnReasoningContents) {
			this.returnReasoningContents = returnReasoningContents;
			return this;
		}

		public AgentScopeAgentBuilder outputKey(String outputKey) {
			this.outputKey = outputKey;
			return this;
		}

		public AgentScopeAgentBuilder outputKeyStrategy(KeyStrategy outputKeyStrategy) {
			this.outputKeyStrategy = outputKeyStrategy;
			return this;
		}

		public AgentScopeAgentBuilder stateSerializer(StateSerializer stateSerializer) {
			this.stateSerializer = stateSerializer;
			return this;
		}

		public AgentScopeAgent build() {
			return new AgentScopeAgent(this);
		}
	}
}
