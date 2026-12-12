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
package com.alibaba.cloud.ai.graph.agent.tools;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.extension.interceptor.SubAgentInterceptor;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.task.DefaultTaskRepository;
import com.alibaba.cloud.ai.graph.agent.tools.task.TaskTool;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A task runs its sub-agent on a thread of its own. Without a ShellToolAgentHook, the
 * shell tool starts a session for that thread on first use, and nothing else stops it,
 * so the task must release it when it ends.
 */
class TaskShellSessionReleaseTest {

	@TempDir
	Path workspace;

	private final List<String> shellThreadIds = new CopyOnWriteArrayList<>();

	/** Asks for {@code echo hi} once, then answers "done". */
	private final ChatModel chatModel = new ChatModel() {
		@Override
		public ChatResponse call(Prompt prompt) {
			List<Message> messages = prompt.getInstructions();
			if (messages.get(messages.size() - 1) instanceof ToolResponseMessage) {
				return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
			}
			var call = new AssistantMessage.ToolCall("call-1", "function", "shell", "{\"command\":\"echo hi\"}");
			return new ChatResponse(
					List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(call)).build())));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}
	};

	@Test
	void taskToolStopsTheShellSessionOfItsThread() {
		ReactAgent subAgent = ReactAgent.builder()
			.name("worker")
			.model(chatModel)
			.tools(recordingShell())
			.saver(new MemorySaver())
			.build();
		TaskTool taskTool = new TaskTool(Map.of("Worker", subAgent), new DefaultTaskRepository());

		String result = taskTool.apply(new TaskTool.Request("run", "run echo", "Worker", false),
				new ToolContext(Map.of()));

		assertThat(result).isEqualTo("done");
		assertThat(shellThreadIds).hasSize(1);
		assertThat(ShellSessionManager.isSessionInRegistry(shellThreadIds.get(0))).isFalse();
	}

	@Test
	void subAgentInterceptorStopsTheShellSessionOfItsThread() {
		SubAgentInterceptor interceptor = SubAgentInterceptor.builder()
			.defaultModel(chatModel)
			.defaultTools(List.of(recordingShell()))
			.build();

		String result = interceptor.getTools()
			.get(0)
			.call("{\"description\":\"run echo\",\"subagent_type\":\"general-purpose\"}");

		assertThat(result).contains("done");
		assertThat(shellThreadIds).hasSize(1);
		assertThat(ShellSessionManager.isSessionInRegistry(shellThreadIds.get(0))).isFalse();
	}

	/**
	 * With sync tools wrapped as async and the tool executor saturated, the task's shell
	 * call is still queued when it times out and the task ends: the thread has no session
	 * and no start in flight yet, so the release finds nothing to stop. When the executor
	 * gets to the call afterwards, it must fail instead of starting a shell for the
	 * discarded thread, which nothing would stop.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void shellCallQueuedUntilAfterTheTaskEndedStartsNoShell() throws Exception {
		CountDownLatch workerBusy = new CountDownLatch(1);
		ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
		CompletableFuture<String> lateCall = new CompletableFuture<>();
		try {
			// Keep the only worker busy, so that the shell call waits in the queue.
			toolExecutor.submit(() -> {
				workerBusy.await();
				return null;
			});
			ReactAgent subAgent = ReactAgent.builder()
				.name("worker")
				.model(chatModel)
				.tools(recordingShell(lateCall))
				.saver(new MemorySaver())
				.executor(toolExecutor)
				.wrapSyncToolsAsAsync(true)
				.toolExecutionTimeout(Duration.ofMillis(200))
				.build();
			TaskTool taskTool = new TaskTool(Map.of("Worker", subAgent), new DefaultTaskRepository());
			long shellsBefore = liveChildProcesses();

			String result = taskTool.apply(new TaskTool.Request("run", "run echo", "Worker", false),
					new ToolContext(Map.of()));

			assertThat(result).isEqualTo("done");
			assertThat(shellThreadIds).as("shell calls that ran before the task ended").isEmpty();

			workerBusy.countDown();
			String lateResult = lateCall.get(30, TimeUnit.SECONDS);

			assertThat(shellThreadIds).hasSize(1);
			assertThat(ShellSessionManager.isSessionInRegistry(shellThreadIds.get(0)))
				.as("shell session registered for the thread of the finished task")
				.isFalse();
			assertThat(liveChildProcesses()).as("shells running after the late call").isEqualTo(shellsBefore);
			assertThat(lateResult).contains("Error:").contains("was released before this command started");
		}
		finally {
			workerBusy.countDown();
			toolExecutor.shutdownNow();
			shellThreadIds.forEach(ShellSessionManager::releaseSession);
		}
	}

	private static long liveChildProcesses() {
		return ProcessHandle.current().children().filter(ProcessHandle::isAlive).count();
	}

	private ToolCallback recordingShell() {
		return recordingShell(new CompletableFuture<>());
	}

	/**
	 * The shell tool, recording the thread each command runs on and completing
	 * {@code callResult} with what a command returned. It is state-aware, as the shell
	 * tool's own callback is, so that it gets the run config.
	 */
	private ToolCallback recordingShell(CompletableFuture<String> callResult) {
		ToolCallback shell = ShellTool.builder(workspace.toString()).build();
		return new StateAwareToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return shell.getToolDefinition();
			}

			@Override
			public ToolMetadata getToolMetadata() {
				return shell.getToolMetadata();
			}

			@Override
			public String call(String toolInput) {
				return shell.call(toolInput);
			}

			@Override
			public String call(String toolInput, ToolContext toolContext) {
				RunnableConfig config = (RunnableConfig) toolContext.getContext()
					.get(ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY);
				config.threadId().ifPresent(shellThreadIds::add);
				try {
					String result = shell.call(toolInput, toolContext);
					callResult.complete(result);
					return result;
				}
				catch (RuntimeException e) {
					callResult.completeExceptionally(e);
					throw e;
				}
			}
		};
	}

}
