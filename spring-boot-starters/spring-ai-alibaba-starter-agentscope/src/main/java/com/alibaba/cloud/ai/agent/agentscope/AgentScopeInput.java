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

import com.alibaba.cloud.ai.agent.agentscope.flow.AgentScopeRoutingNode;
import com.alibaba.cloud.ai.graph.OverAllState;
import io.agentscope.core.message.Msg;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

record AgentScopeInput(String name, String inputKey, Function<OverAllState, List<Message>> mapper, String instruction) {

	List<Msg> resolve(OverAllState state, boolean history) {
		List<Message> messages = new ArrayList<>();
		String routedKey = name + "_input";
		boolean routed = state.value(AgentScopeRoutingNode.SELECTED, List.class)
				.map(names -> names.contains(name)).orElse(false);
		if (mapper != null) {
			messages.addAll(mapper.apply(state.snapShot().orElseThrow()));
		}
		else if (inputKey != null) {
			add(messages, state.data().get(inputKey), inputKey, name);
		}
		else {
			List<Message> previous = history(state, name);
			if (history) {
				messages.addAll(previous);
			}
			if (routed) {
				if (instruction == null || !instruction.contains("{" + routedKey + "}")) {
					add(messages, state.data().get(routedKey), routedKey, name);
				}
			}
			else if (messages.isEmpty() && !StringUtils.hasText(instruction)) {
				// A checkpoint can still contain the previous turn's input field.
				for (int i = previous.size() - 1; i >= 0; i--) {
					if (previous.get(i) instanceof UserMessage user) {
						messages.add(user);
						break;
					}
				}
				if (messages.isEmpty()) {
					add(messages, state.data().get("input"), "input", name);
				}
			}
		}
		if (StringUtils.hasText(instruction)) {
			Map<String, Object> params = new HashMap<>();
			state.data().forEach((key, value) -> params.put(key, renderValue(value)));
			try {
				messages.add(new UserMessage(PromptTemplate.builder().template(instruction).build().render(params)));
			}
			catch (RuntimeException ex) {
				throw new IllegalArgumentException(name + " invalid instruction " + instruction + ": " + ex.getMessage(), ex);
			}
		}
		if (messages.isEmpty()) {
			throw new IllegalArgumentException(name + " has no input for " + (inputKey == null ? "messages" : inputKey));
		}
		return AgentScopeMessageUtils.toAgentScopeMessages(messages);
	}

	static List<Message> history(OverAllState state, String name) {
		List<Message> messages = new ArrayList<>();
		state.value("messages").ifPresent(value -> add(messages, value, "messages", name));
		return messages;
	}

	private static void add(List<Message> result, Object value, String key, String name) {
		if (value instanceof Message message) {
			result.add(message);
		}
		else if (value instanceof String text && !text.isBlank()) {
			result.add(new UserMessage(text));
		}
		else if (value instanceof List<?> list && (!list.isEmpty() || key.equals("messages"))) {
			list.forEach(item -> add(result, item, key, name));
		}
		else {
			throw new IllegalArgumentException(name + " missing or unsupported input field " + key);
		}
	}

	private static Object renderValue(Object value) {
		if (value instanceof Message message) {
			return message.getText();
		}
		if (value instanceof List<?> list) {
			return list.stream().map(AgentScopeInput::renderValue).toList().toString();
		}
		return value;
	}
}
