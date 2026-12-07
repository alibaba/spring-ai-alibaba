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
package com.alibaba.cloud.ai.graph.agent.flow.strategy;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.agent.flow.builder.FlowGraphBuilder;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointDeltaReducer;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class FlowGraphBuildingStrategyTest {

	@Test
	void messagesStrategyAllowsRepeatedUserMessages() {
		FlowGraphBuilder.FlowGraphConfig config = FlowGraphBuilder.FlowGraphConfig.builder().name("test");

		Map<String, KeyStrategy> keyStrategies = new SequentialGraphBuildingStrategy()
			.generateKeyStrategyFactory(config)
			.apply();

		KeyStrategy messagesStrategy = keyStrategies.get("messages");
		List<Object> oldMessages = List.of(new UserMessage("continue"), new AssistantMessage("ok"));
		List<Object> newMessages = List.of(new UserMessage("continue"));

		Object merged = messagesStrategy.apply(oldMessages, newMessages);

		assertEquals(3, ((List<?>) merged).size());
	}

	@Test
	void messagesStrategyMergesNestedFlowHistoryWithoutDuplicates() {
		FlowGraphBuilder.FlowGraphConfig config = FlowGraphBuilder.FlowGraphConfig.builder().name("test");

		Map<String, KeyStrategy> keyStrategies = new SequentialGraphBuildingStrategy()
			.generateKeyStrategyFactory(config)
			.apply();

		KeyStrategy messagesStrategy = keyStrategies.get("messages");
		UserMessage firstUser = new UserMessage("hello");
		AssistantMessage firstAssistant = new AssistantMessage("hi");
		UserMessage secondUser = new UserMessage("continue");
		AssistantMessage secondAssistant = new AssistantMessage("ok");

		List<Object> parentMessages = List.of(firstUser, firstAssistant);
		List<Object> childFullHistory = List.of(firstUser, firstAssistant, secondUser, secondAssistant);

		Object merged = messagesStrategy.apply(parentMessages, childFullHistory);

		assertEquals(List.of(firstUser, firstAssistant, secondUser, secondAssistant), merged);
	}

	@Test
	void messagesStrategyIsAReplayableCheckpointDeltaReducer() {
		assertInstanceOf(CheckpointDeltaReducer.class, new MessageAppendStrategy());
		assertEquals(MessageAppendStrategy.REDUCER_ID,
				((CheckpointDeltaReducer) new MessageAppendStrategy()).checkpointReducerId());
	}

	/**
	 * A nested flow returns its full history. After a checkpoint round-trip the message
	 * instances are rebuilt, so the snapshot prefix can only be recognised by the stable
	 * messageId; without it, replaying the recorded input would append the whole history
	 * again.
	 */
	@Test
	void snapshotIsStillTrimmedAfterTheInstancesAreRebuilt() {
		MessageAppendStrategy strategy = new MessageAppendStrategy();

		// Same ids, different instances: this is what a checkpoint round-trip yields.
		List<Object> restoredParent = List.of(userMessage("hello", "m-1"), userMessage("hi", "m-2"));
		List<Object> replayedSnapshot = List.of(userMessage("hello", "m-1"), userMessage("hi", "m-2"),
				userMessage("continue", "m-3"));

		Object merged = strategy.apply(restoredParent, replayedSnapshot);

		assertEquals(3, ((List<?>) merged).size(), "replay must not duplicate the restored history");
	}

	/**
	 * The nested flow returns the parent's history with one entry edited in place. The
	 * entry keeps its messageId, so a pure snapshot trim would discard the edit; the merged
	 * state must carry the new content exactly once.
	 */
	@Test
	void messagesStrategyKeepsAnEditInsideTheNestedFlowSnapshot() {
		MessageAppendStrategy strategy = new MessageAppendStrategy();

		List<Object> parentMessages = List.of(userMessage("hello", "m-1"),
				assistantMessage("thinking", "m-2"));
		List<Object> childFullHistory = List.of(userMessage("hello", "m-1"),
				assistantMessage("thinking harder", "m-2"), userMessage("continue", "m-3"));

		List<?> merged = (List<?>) strategy.apply(parentMessages, childFullHistory);

		assertEquals(3, merged.size(), "the edited entry must be replaced, not appended");
		assertEquals("hello", ((UserMessage) merged.get(0)).getText());
		assertEquals("thinking harder", ((AssistantMessage) merged.get(1)).getText());
		assertEquals("continue", ((UserMessage) merged.get(2)).getText());
	}

	/**
	 * Same-size case: the edit is the whole delta, so nothing may be returned unchanged.
	 */
	@Test
	void messagesStrategyKeepsAnEditWhenTheSnapshotSizeDoesNotChange() {
		MessageAppendStrategy strategy = new MessageAppendStrategy();

		List<Object> parentMessages = List.of(userMessage("hello", "m-1"), assistantMessage("old", "m-2"));
		List<Object> childFullHistory = List.of(userMessage("hello", "m-1"), assistantMessage("new", "m-2"));

		List<?> merged = (List<?>) strategy.apply(parentMessages, childFullHistory);

		assertEquals(2, merged.size());
		assertEquals("new", ((AssistantMessage) merged.get(1)).getText());
	}

	private static UserMessage userMessage(String text, String id) {
		return UserMessage.builder().text(text).metadata(Map.of(MessageIdStrategy.MESSAGE_ID, id)).build();
	}

	private static AssistantMessage assistantMessage(String text, String id) {
		return AssistantMessage.builder().content(text).properties(Map.of(MessageIdStrategy.MESSAGE_ID, id)).build();
	}

	@Test
	void messagesStrategyDoesNotStripRepeatedContentDelta() {
		FlowGraphBuilder.FlowGraphConfig config = FlowGraphBuilder.FlowGraphConfig.builder().name("test");

		Map<String, KeyStrategy> keyStrategies = new SequentialGraphBuildingStrategy()
			.generateKeyStrategyFactory(config)
			.apply();

		KeyStrategy messagesStrategy = keyStrategies.get("messages");
		List<Object> oldMessages = List.of(new UserMessage("x"));
		List<Object> newMessages = List.of(new UserMessage("x"), new UserMessage("x"));

		Object merged = messagesStrategy.apply(oldMessages, newMessages);

		assertEquals(3, ((List<?>) merged).size());
	}

}
