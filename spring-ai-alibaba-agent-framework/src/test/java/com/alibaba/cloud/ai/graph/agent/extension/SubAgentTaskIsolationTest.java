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
package com.alibaba.cloud.ai.graph.agent.extension;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.extension.interceptor.SubAgentInterceptor;
import com.alibaba.cloud.ai.graph.agent.tools.task.TaskTool;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Each task tool call must start a sub-agent with a fresh context, even though the
 * sub-agent instance (and its checkpoint saver) is shared by every call.
 */
class SubAgentTaskIsolationTest {

	private final List<Prompt> prompts = new CopyOnWriteArrayList<>();

	private final ChatModel chatModel = new ChatModel() {
		@Override
		public ChatResponse call(Prompt prompt) {
			prompts.add(prompt);
			return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}
	};

	@Test
	void subAgentInterceptorTasksDoNotSeeEarlierTasks() {
		SubAgentInterceptor interceptor = SubAgentInterceptor.builder().defaultModel(chatModel).build();
		var taskTool = interceptor.getTools().get(0);

		taskTool.call("{\"description\":\"alpha task\",\"subagent_type\":\"general-purpose\"}");
		taskTool.call("{\"description\":\"beta task\",\"subagent_type\":\"general-purpose\"}");

		assertThat(prompts).hasSize(2);
		assertThat(prompts.get(1).getContents()).contains("beta task").doesNotContain("alpha task");
	}

	@Test
	void taskToolTasksDoNotSeeEarlierTasks() {
		ReactAgent subAgent = ReactAgent.builder()
			.name("explore")
			.model(chatModel)
			.saver(new MemorySaver())
			.build();
		TaskTool taskTool = new TaskTool(Map.of("Explore", subAgent),
				new com.alibaba.cloud.ai.graph.agent.tools.task.DefaultTaskRepository());

		taskTool.apply(new TaskTool.Request("first", "alpha task", "Explore", false), new ToolContext(Map.of()));
		taskTool.apply(new TaskTool.Request("second", "beta task", "Explore", false), new ToolContext(Map.of()));

		assertThat(prompts).hasSize(2);
		assertThat(prompts.get(1).getContents()).contains("beta task").doesNotContain("alpha task");
	}

}
