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
import com.alibaba.cloud.ai.graph.agent.interceptor.toolretry.ToolRetryInterceptor;
import com.alibaba.cloud.ai.graph.agent.tools.task.AgentSpec;
import com.alibaba.cloud.ai.graph.agent.tools.task.AgentSpecReactAgentFactory;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentToolObservationTest {

	@Test
	void shouldCreateSpringAiObservationForToolExecution() throws Exception {
		assertToolObservation(false);
	}

	@Test
	void shouldUseObservationRegistryFromCompileConfig() throws Exception {
		assertToolObservation(true);
	}

	@Test
	void shouldMarkHandledToolFailureOnObservation() throws Exception {
		ObservationRegistry observationRegistry = ObservationRegistry.create();
		List<ToolCallingObservationContext> stoppedToolObservations = new CopyOnWriteArrayList<>();
		AtomicInteger observedErrors = new AtomicInteger();
		observationRegistry.observationConfig()
			.observationHandler(new ToolObservationCollector(stoppedToolObservations, observedErrors));
		ToolCallback failingTool = FunctionToolCallback.builder("failing_tool", (ObservedRequest request) -> {
			throw new IllegalStateException("tool failed");
		})
			.description("Always fails")
			.inputType(ObservedRequest.class)
			.build();
		ReactAgent agent = ReactAgent.builder()
			.name("failing_tool_agent")
			.model(new ToolCallingChatModel("failing_tool"))
			.tools(failingTool)
			.observationRegistry(observationRegistry)
			.build();

		agent.call("invoke the failing tool");

		assertEquals(1, stoppedToolObservations.size());
		assertEquals(1, observedErrors.get());
	}

	@Test
	void shouldForwardObservationRegistryFromAgentSpecFactory() throws Exception {
		ObservationRegistry observationRegistry = ObservationRegistry.create();
		List<ToolCallingObservationContext> stoppedToolObservations = new CopyOnWriteArrayList<>();
		observationRegistry.observationConfig()
			.observationHandler(new ToolObservationCollector(stoppedToolObservations));
		ToolCallback observedTool = observedTool();
		ChatClient chatClient = ChatClient.builder(new ToolCallingChatModel(), observationRegistry, null, null).build();
		AgentSpecReactAgentFactory factory = AgentSpecReactAgentFactory.builder()
			.chatClient(chatClient)
			.defaultTools(observedTool)
			.observationRegistry(observationRegistry)
			.build();

		ReactAgent agent = factory.create(AgentSpec.of("spec_agent", "test agent", "use the tool"));
		agent.call("invoke the observed tool");

		assertEquals(1, stoppedToolObservations.size());
	}

	@Test
	void shouldPropagateParentObservationIntoParallelToolWorkers() throws Exception {
		ObservationRegistry observationRegistry = ObservationRegistry.create();
		List<ToolCallingObservationContext> stoppedToolObservations = new CopyOnWriteArrayList<>();
		observationRegistry.observationConfig()
			.observationHandler(new ToolObservationCollector(stoppedToolObservations));
		ReactAgent agent = ReactAgent.builder()
			.name("parallel_observed_agent")
			.model(new MultiToolCallingChatModel("first_tool", "second_tool"))
			.tools(observedTool("first_tool"), observedTool("second_tool"))
			.parallelToolExecution(true)
			.observationRegistry(observationRegistry)
			.build();
		Observation parent = Observation.start("parent", observationRegistry);

		try (Observation.Scope scope = parent.openScope()) {
			agent.call("invoke both tools");
		}
		finally {
			parent.stop();
		}

		assertEquals(2, stoppedToolObservations.size());
		stoppedToolObservations.forEach(context -> assertSame(parent, context.getParentObservation()));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void shouldStopEachParallelRetryObservation(boolean rethrowToolFailure) throws Exception {
		ObservationRegistry registry = ObservationRegistry.create();
		List<ToolCallingObservationContext> observations = new CopyOnWriteArrayList<>();
		AtomicInteger errors = new AtomicInteger();
		registry.observationConfig().observationHandler(new ToolObservationCollector(observations, errors));
		AtomicInteger attempts = new AtomicInteger();
		ToolCallback retryingTool = FunctionToolCallback.builder("retrying_tool", (ObservedRequest request) -> {
			if (attempts.getAndIncrement() == 0) {
				throw new IllegalStateException("first attempt failed");
			}
			return "retry succeeded";
		}).description("Succeeds on retry").inputType(ObservedRequest.class).build();
		ReactAgent agent = ReactAgent.builder()
			.name("parallel_retry_agent")
			.model(new MultiToolCallingChatModel("retrying_tool", "other_tool"))
			.tools(retryingTool, observedTool("other_tool"))
			.interceptors(ToolRetryInterceptor.builder().maxAttempts(2).initialDelay(1).jitter(false).build())
			.toolExecutionExceptionProcessor(failure -> {
				if (rethrowToolFailure) {
					throw failure;
				}
				return "handled failure";
			})
			.parallelToolExecution(true)
			.observationRegistry(registry)
			.build();

		agent.call("invoke both tools");

		assertEquals(2, attempts.get());
		assertEquals(3, observations.size());
		assertEquals(2, observations.stream()
			.filter(context -> context.getToolDefinition().name().equals("retrying_tool"))
			.count());
		assertEquals(1, errors.get());
	}

	@Test
	void shouldCompleteParallelToolObservationWhenOuterTimeoutWins() throws Exception {
		ObservationRegistry observationRegistry = ObservationRegistry.create();
		List<ToolCallingObservationContext> stoppedToolObservations = new CopyOnWriteArrayList<>();
		AtomicInteger observedErrors = new AtomicInteger();
		observationRegistry.observationConfig()
			.observationHandler(new ToolObservationCollector(stoppedToolObservations, observedErrors));
		CountDownLatch releaseSlowTool = new CountDownLatch(1);
		ToolCallback slowTool = FunctionToolCallback.builder("slow_tool", (ObservedRequest request) -> {
			try {
				releaseSlowTool.await(2, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return "slow";
		})
			.description("Waits until released")
			.inputType(ObservedRequest.class)
			.build();
		ReactAgent agent = ReactAgent.builder()
			.name("parallel_timeout_agent")
			.model(new MultiToolCallingChatModel("slow_tool", "fast_tool"))
			.tools(slowTool, observedTool("fast_tool"))
			.parallelToolExecution(true)
			.toolExecutionTimeout(Duration.ofMillis(50))
			.observationRegistry(observationRegistry)
			.build();

		try {
			agent.call("invoke both tools");
			assertEquals(2, stoppedToolObservations.size());
			assertEquals(1, observedErrors.get());
			assertTrue(stoppedToolObservations.stream()
				.anyMatch(context -> context.getToolDefinition().name().equals("slow_tool")));
		}
		finally {
			releaseSlowTool.countDown();
		}
	}

	private static void assertToolObservation(boolean useCompileConfigRegistry) throws Exception {
		ObservationRegistry observationRegistry = ObservationRegistry.create();
		List<ToolCallingObservationContext> stoppedToolObservations = new CopyOnWriteArrayList<>();
		observationRegistry.observationConfig()
			.observationHandler(new ToolObservationCollector(stoppedToolObservations));
		ToolCallback observedTool = observedTool();
		Builder agentBuilder = ReactAgent.builder()
			.name("observed_agent")
			.model(new ToolCallingChatModel())
			.tools(observedTool);
		if (useCompileConfigRegistry) {
			agentBuilder.compileConfig(CompileConfig.builder().observationRegistry(observationRegistry).build());
		}
		else {
			agentBuilder.observationRegistry(observationRegistry);
		}
		ReactAgent agent = agentBuilder.build();

		agent.call("invoke the observed tool");

		assertEquals(1, stoppedToolObservations.size());
		ToolCallingObservationContext context = stoppedToolObservations.get(0);
		assertEquals("spring.ai.tool", context.getName());
		assertEquals("tool_call", context.getLowCardinalityKeyValue("spring.ai.kind").getValue());
		assertEquals("observed_tool", context.getToolDefinition().name());
		assertEquals("{\"value\":\"hello\"}", context.getToolCallArguments());
		assertEquals("\"observed:hello\"", context.getToolCallResult());
	}

	private static ToolCallback observedTool() {
		return observedTool("observed_tool");
	}

	private static ToolCallback observedTool(String name) {
		return FunctionToolCallback.builder(name,
				(ObservedRequest request) -> "observed:" + request.value)
			.description("Returns an observed value")
			.inputType(ObservedRequest.class)
			.build();
	}

	private static class MultiToolCallingChatModel implements ChatModel {

		private final AtomicInteger callCount = new AtomicInteger();

		private final List<String> toolNames;

		private MultiToolCallingChatModel(String... toolNames) {
			this.toolNames = List.of(toolNames);
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			AssistantMessage response = this.callCount.getAndIncrement() == 0
					? AssistantMessage.builder()
						.content("")
						.toolCalls(this.toolNames.stream()
							.map(name -> new AssistantMessage.ToolCall("call-" + name, "function", name,
									"{\"value\":\"hello\"}"))
							.toList())
						.build()
					: new AssistantMessage("done");
			return new ChatResponse(List.of(new Generation(response)));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}

	}

	private static class ToolCallingChatModel implements ChatModel {

		private final AtomicInteger callCount = new AtomicInteger();

		private final String toolName;

		private ToolCallingChatModel() {
			this("observed_tool");
		}

		private ToolCallingChatModel(String toolName) {
			this.toolName = toolName;
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			AssistantMessage response = callCount.getAndIncrement() == 0
					? AssistantMessage.builder()
						.content("")
						.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", this.toolName,
								"{\"value\":\"hello\"}")))
						.build()
					: new AssistantMessage("done");
			return new ChatResponse(List.of(new Generation(response)));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}
	}

	private record ToolObservationCollector(List<ToolCallingObservationContext> observations, AtomicInteger errors)
			implements ObservationHandler<ToolCallingObservationContext> {

		private ToolObservationCollector(List<ToolCallingObservationContext> observations) {
			this(observations, new AtomicInteger());
		}

		@Override
		public void onError(ToolCallingObservationContext context) {
			this.errors.incrementAndGet();
		}

		@Override
		public void onStop(ToolCallingObservationContext context) {
			this.observations.add(context);
		}

		@Override
		public boolean supportsContext(Observation.Context context) {
			return context instanceof ToolCallingObservationContext;
		}

	}

	private static class ObservedRequest {

		public String value;
	}

}
