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
package com.alibaba.cloud.ai.graph;

import com.alibaba.cloud.ai.graph.state.RemoveByHash;
import com.alibaba.cloud.ai.graph.state.RemoveByValue;
import com.alibaba.cloud.ai.graph.state.RemoveMessage;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;
import com.alibaba.cloud.ai.graph.state.SequentialUpdates;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig.node_async;
import static com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy.MESSAGE_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OverAllStateSequentialUpdatesTest {

	@Test
	void sequentialUpdatesFlattensNestedBatchesInOrder() {
		SequentialUpdates nested = SequentialUpdates.of(List.of("a", SequentialUpdates.of(List.of("b", "c"))));
		SequentialUpdates combined = SequentialUpdates.append(nested, SequentialUpdates.of(List.of("d")));

		assertEquals(List.of("a", "b", "c", "d"), combined.updates());
		List<Object> iterated = new ArrayList<>();
		combined.forEach(iterated::add);
		assertEquals(List.of("a", "b", "c", "d"), iterated);

		SequentialUpdates prepended = SequentialUpdates.append("x", SequentialUpdates.of(List.of("y", "z")));
		assertEquals(List.of("x", "y", "z"), prepended.updates());

		assertThrows(UnsupportedOperationException.class, () -> combined.updates().add("e"));
	}

	@Test
	void customReducerAppliedOncePerStepInCallOrder() {
		List<String> instanceTrace = new ArrayList<>();
		KeyStrategy instanceRecorder = recordingReducer(instanceTrace);
		OverAllState state = OverAllStateBuilder.builder()
				.withData(Map.of("k", "init"))
				.withKeyStrategy("k", instanceRecorder)
				.build();

		SequentialUpdates batch = SequentialUpdates.of(List.of("s1", "s2", "s3"));
		state.updateState(Map.of("k", batch));

		assertEquals(List.of("init->s1", "(init->s1)->s2", "((init->s1)->s2)->s3"), instanceTrace);
		assertEquals("(((init->s1)->s2)->s3)", state.value("k").orElseThrow());

		List<String> staticTrace = new ArrayList<>();
		KeyStrategy staticRecorder = recordingReducer(staticTrace);
		Map<String, Object> merged = OverAllState.updateState(Map.of("k", "init"), Map.of("k", batch),
				Map.of("k", staticRecorder));

		assertEquals(instanceTrace, staticTrace);
		assertEquals("(((init->s1)->s2)->s3)", merged.get("k"));

		instanceTrace.clear();
		staticTrace.clear();
		state.updateState(Map.of("k", SequentialUpdates.of(List.of())));
		Map<String, Object> emptyMerged = OverAllState.updateState(Map.of("k", "init"),
				Map.of("k", SequentialUpdates.of(List.of())), Map.of("k", staticRecorder));

		assertTrue(instanceTrace.isEmpty());
		assertTrue(staticTrace.isEmpty());
		assertEquals("(((init->s1)->s2)->s3)", state.value("k").orElseThrow());
		assertEquals("init", emptyMerged.get("k"));
	}

	@Test
	void markForRemovalMidSequenceResetsSubsequentStepsAndCanEndInRemoval() {
		List<String> resetTrace = new ArrayList<>();
		OverAllState resetState = OverAllStateBuilder.builder()
				.withData(Map.of("k", "init"))
				.withKeyStrategy("k", recordingReducer(resetTrace))
				.build();

		resetState.updateState(Map.of("k", SequentialUpdates.of(List.of(OverAllState.MARK_FOR_REMOVAL, "reborn"))));

		assertEquals(List.of("null->reborn"), resetTrace);
		assertEquals("(null->reborn)", resetState.value("k").orElseThrow());

		List<String> endRemovedTrace = new ArrayList<>();
		OverAllState endRemovedState = OverAllStateBuilder.builder()
				.withData(Map.of("k", "init"))
				.withKeyStrategy("k", recordingReducer(endRemovedTrace))
				.build();

		SequentialUpdates removeLast = SequentialUpdates.of(List.of("step1", OverAllState.MARK_FOR_REMOVAL));
		endRemovedState.updateState(Map.of("k", removeLast));

		assertEquals(List.of("init->step1"), endRemovedTrace);
		assertTrue(endRemovedState.value("k").isEmpty());

		List<String> staticTrace = new ArrayList<>();
		Map<String, Object> staticResult = OverAllState.updateState(Map.of("k", "init"), Map.of("k", removeLast),
				Map.of("k", recordingReducer(staticTrace)));

		assertEquals(List.of("init->step1"), staticTrace);
		assertFalse(staticResult.containsKey("k"));
	}

	@Test
	void appendStrategyMidSequenceRemovalsAndReplaceAllMarkers() {
		UserMessage m0 = new UserMessage("m0");
		UserMessage m1 = new UserMessage("m1");
		UserMessage m2 = new UserMessage("m2");
		UserMessage m3 = new UserMessage("m3");
		UserMessage m4 = new UserMessage("m4");

		OverAllState replaceState = stateWithMessagesStrategy(new AppendStrategy(), List.of(m0, m1));
		Message replaceEmitted = replaceState.updateStateTrackingSequentialMessage(Map.of("messages",
				SequentialUpdates.of(List.of(m2, RemoveByValue.of(m1), ReplaceAllWith.of(List.of(m3)), m4))));
		assertEquals(List.of(m3, m4), messagesOf(replaceState));
		assertSame(m4, replaceEmitted);

		OverAllState survivingState = stateWithMessagesStrategy(new AppendStrategy(), List.of(m0));
		Message survivingEmitted = survivingState.updateStateTrackingSequentialMessage(
				Map.of("messages", SequentialUpdates.of(List.of(m1, m2, RemoveByValue.of(m1)))));
		assertEquals(List.of(m0, m2), messagesOf(survivingState));
		assertSame(m2, survivingEmitted);

		OverAllState removeByValueState = stateWithMessagesStrategy(new AppendStrategy(), List.of(m0));
		Message removedByValueEmitted = removeByValueState.updateStateTrackingSequentialMessage(
				Map.of("messages", SequentialUpdates.of(List.of(m1, RemoveByValue.of(m1)))));
		assertEquals(List.of(m0), messagesOf(removeByValueState));
		assertNull(removedByValueEmitted);

		OverAllState removeByHashState = stateWithMessagesStrategy(new AppendStrategy(), List.of(m0));
		Message removedByHashEmitted = removeByHashState.updateStateTrackingSequentialMessage(
				Map.of("messages", SequentialUpdates.of(List.of(m1, RemoveByHash.of(m1)))));
		assertEquals(List.of(m0), messagesOf(removeByHashState));
		assertNull(removedByHashEmitted);
	}

	@Test
	void messageIdStrategyMidSequenceUpdateAndRemoveMessage() {
		UserMessage oldU1 = user("old", "u1");
		UserMessage keepU2 = user("keep", "u2");
		UserMessage updatedU1 = user("updated", "u1");
		UserMessage tempT1 = user("temp", "t1");
		UserMessage ephemeralE1 = user("ephemeral", "e1");

		OverAllState state = stateWithMessagesStrategy(new MessageIdStrategy(), List.of(oldU1, keepU2));
		Message emitted = state.updateStateTrackingSequentialMessage(
				Map.of("messages", SequentialUpdates.of(List.of(updatedU1, tempT1, new RemoveMessage("t1")))));

		assertEquals(List.of(updatedU1, keepU2), messagesOf(state));
		assertSame(updatedU1, emitted);

		OverAllState ephemeralState = stateWithMessagesStrategy(new MessageIdStrategy(), List.of(oldU1, keepU2));
		Message ephemeralEmitted = ephemeralState.updateStateTrackingSequentialMessage(
				Map.of("messages", SequentialUpdates.of(List.of(ephemeralE1, new RemoveMessage("e1")))));

		assertEquals(List.of(oldU1, keepU2), messagesOf(ephemeralState));
		assertNull(ephemeralEmitted);
	}

	@Test
	void replaceStrategyEmitsLastNonRemovedStepMessage() {
		UserMessage m1 = new UserMessage("m1");
		UserMessage m2 = new UserMessage("m2");

		OverAllState state = OverAllStateBuilder.builder()
				.withKeyStrategy("messages", KeyStrategy.REPLACE)
				.build();

		Message lastEmitted = state
				.updateStateTrackingSequentialMessage(Map.of("messages", SequentialUpdates.of(List.of(m1, m2))));
		assertSame(m2, state.value("messages").orElseThrow());
		assertSame(m2, lastEmitted);

		Message removedEmitted = state.updateStateTrackingSequentialMessage(
				Map.of("messages", SequentialUpdates.of(List.of(m1, OverAllState.MARK_FOR_REMOVAL))));
		assertTrue(state.value("messages").isEmpty());
		assertNull(removedEmitted);

		Message rebornEmitted = state.updateStateTrackingSequentialMessage(
				Map.of("messages", SequentialUpdates.of(List.of(m1, OverAllState.MARK_FOR_REMOVAL, m2))));
		assertSame(m2, state.value("messages").orElseThrow());
		assertSame(m2, rebornEmitted);
	}

	@Test
	void customMessageReducerTracksEmittedMessageAcrossFilteringTrimmingAndReordering() {
		UserMessage hist = new UserMessage("hist");
		UserMessage accepted = new UserMessage("accepted");
		UserMessage rejected = new UserMessage("reject-me");

		OverAllState filteringState = stateWithMessagesStrategy(rejectByTextReducer("reject"), List.of(hist));
		Message filteringEmitted = filteringState.updateStateTrackingSequentialMessage(
				Map.of("messages", SequentialUpdates.of(List.of(accepted, rejected))));
		assertEquals(List.of(hist, accepted), messagesOf(filteringState));
		assertSame(accepted, filteringEmitted);

		UserMessage a = new UserMessage("a");
		UserMessage b = new UserMessage("b");
		UserMessage c = new UserMessage("c");
		KeyStrategy rejectAndTrimTail = (oldVal, newVal) -> {
			List<Message> current = copyMessages(oldVal);
			if (current.size() >= 3) {
				return List.copyOf(current.subList(0, current.size() - 1));
			}
			if (newVal instanceof Message msg) {
				current.add(msg);
			}
			else if (newVal instanceof List<?> list) {
				for (Object item : list) {
					if (item instanceof Message msg) {
						current.add(msg);
					}
				}
			}
			return List.copyOf(current);
		};
		OverAllState trimState = stateWithMessagesStrategy(rejectAndTrimTail, List.of(a, b, c));
		Message trimEmitted = trimState
				.updateStateTrackingSequentialMessage(Map.of("messages", SequentialUpdates.of(List.of(a))));
		assertEquals(List.of(a, b), messagesOf(trimState));
		assertNull(trimEmitted);

		KeyStrategy moveMatchingToFront = (oldVal, newVal) -> {
			List<Message> current = copyMessages(oldVal);
			if (newVal instanceof Message incoming) {
				if (current.remove(incoming)) {
					current.add(0, incoming);
				}
				else {
					current.add(incoming);
				}
			}
			else if (newVal instanceof List<?> list) {
				for (Object item : list) {
					if (item instanceof Message msg) {
						current.add(msg);
					}
				}
			}
			return List.copyOf(current);
		};
		OverAllState reorderState = stateWithMessagesStrategy(moveMatchingToFront, List.of(a, b, c));
		Message reorderEmitted = reorderState
				.updateStateTrackingSequentialMessage(Map.of("messages", SequentialUpdates.of(List.of(b))));
		assertEquals(List.of(b, a, c), messagesOf(reorderState));
		assertSame(b, reorderEmitted);
	}

	@Test
	void graphRunnerContextEmitsResolvedSequentialMessageInValuesStreamMode() throws Exception {
		UserMessage hist = new UserMessage("hist");
		UserMessage m1 = new UserMessage("m1");
		UserMessage m2 = new UserMessage("m2");
		KeyStrategy concat = (oldVal, newVal) -> oldVal == null ? String.valueOf(newVal) : oldVal + "|" + newVal;

		CompiledGraph workflow = new StateGraph(() -> Map.of("messages", new AppendStrategy(), "log", concat))
				.addNode("seed", node_async((state, config) -> Map.of("messages", hist, "log", "seed")))
				.addNode("batch", node_async((state, config) -> Map.of(
						"messages", SequentialUpdates.of(List.of(m1, m2, RemoveByValue.of(m2))),
						"log", SequentialUpdates.of(List.of("a", "b")))))
				.addEdge(START, "seed")
				.addEdge("seed", "batch")
				.addEdge("batch", END)
				.compile();

		List<NodeOutput> outputs = workflow
				.stream(Map.of(), RunnableConfig.builder().threadId("seq-emit-values").build())
				.collectList()
				.block();

		StreamingOutput<?> batchOutput = findBatchStreamingOutput(outputs);
		assertEquals(m1, batchOutput.message());
		assertEquals(List.of(hist, m1), messagesOf(batchOutput.state()));
		assertEquals("seed|a|b", batchOutput.state().value("log").orElseThrow());
	}

	@Test
	void graphRunnerContextEmitsNullMessageWhenSequentialBatchLeavesNoNewSurvivingMessage() throws Exception {
		UserMessage hist = new UserMessage("hist");
		UserMessage temp = new UserMessage("temp");

		CompiledGraph workflow = new StateGraph(() -> Map.of("messages", new AppendStrategy()))
				.addNode("seed", node_async((state, config) -> Map.of("messages", hist)))
				.addNode("batch", node_async((state, config) -> Map.of(
						"messages", SequentialUpdates.of(List.of(temp, RemoveByValue.of(temp))))))
				.addEdge(START, "seed")
				.addEdge("seed", "batch")
				.addEdge("batch", END)
				.compile();

		List<NodeOutput> outputs = workflow
				.stream(Map.of(), RunnableConfig.builder().threadId("seq-emit-null").build())
				.collectList()
				.block();

		StreamingOutput<?> batchOutput = findBatchStreamingOutput(outputs);
		assertNull(batchOutput.message());
		assertEquals(List.of(hist), messagesOf(batchOutput.state()));
	}

	@Test
	void graphRunnerContextCustomMessageReducerEmitsSurvivingAcceptedMessage() throws Exception {
		UserMessage hist = new UserMessage("hist");
		UserMessage keep = new UserMessage("keep");
		UserMessage drop = new UserMessage("drop-this");

		CompiledGraph workflow = new StateGraph(() -> Map.of("messages", rejectByTextReducer("drop")))
				.addNode("seed", node_async((state, config) -> Map.of("messages", hist)))
				.addNode("batch", node_async((state, config) -> Map.of(
						"messages", SequentialUpdates.of(List.of(keep, drop)))))
				.addEdge(START, "seed")
				.addEdge("seed", "batch")
				.addEdge("batch", END)
				.compile();

		List<NodeOutput> outputs = workflow
				.stream(Map.of(), RunnableConfig.builder().threadId("seq-emit-custom").build())
				.collectList()
				.block();

		StreamingOutput<?> batchOutput = findBatchStreamingOutput(outputs);
		assertEquals(keep, batchOutput.message());
		assertEquals(List.of(hist, keep), messagesOf(batchOutput.state()));
	}

	@Test
	void patternKeyStrategyRuleAppliesToSequentialUpdates() {
		List<KeyStrategyRule> rules = List
				.of(new KeyStrategyRule(key -> key != null && key.startsWith("items."), new AppendStrategy()));
		OverAllState state = OverAllStateBuilder.builder().withKeyStrategyRules(rules).build();

		state.updateState(Map.of("items.alpha", SequentialUpdates.of(List.of("a", "b"))));
		assertEquals(List.of("a", "b"), state.value("items.alpha").orElseThrow());

		Map<String, Object> merged = OverAllState.updateState(Map.of("items.alpha", List.of("seed")),
				Map.of("items.alpha", SequentialUpdates.of(List.of("a", "b"))), Map.of(), rules);
		assertEquals(List.of("seed", "a", "b"), merged.get("items.alpha"));
	}

	private static KeyStrategy recordingReducer(List<String> trace) {
		return (oldValue, newValue) -> {
			String entry = oldValue + "->" + newValue;
			trace.add(entry);
			return "(" + entry + ")";
		};
	}

	private static KeyStrategy rejectByTextReducer(String forbiddenSubstring) {
		return (oldVal, newVal) -> {
			List<Message> current = copyMessages(oldVal);
			if (newVal instanceof Message msg && !msg.getText().contains(forbiddenSubstring)) {
				current.add(msg);
			}
			else if (newVal instanceof List<?> list) {
				for (Object item : list) {
					if (item instanceof Message msg && !msg.getText().contains(forbiddenSubstring)) {
						current.add(msg);
					}
				}
			}
			return List.copyOf(current);
		};
	}

	private static OverAllState stateWithMessagesStrategy(KeyStrategy strategy, List<Message> initialMessages) {
		OverAllState state = OverAllStateBuilder.builder()
				.withKeyStrategy("messages", strategy)
				.build();
		state.updateState(Map.of("messages", initialMessages));
		return state;
	}

	private static List<Message> copyMessages(Object value) {
		List<Message> result = new ArrayList<>();
		if (value instanceof Message msg) {
			result.add(msg);
		}
		else if (value instanceof List<?> list) {
			for (Object item : list) {
				if (item instanceof Message msg) {
					result.add(msg);
				}
			}
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private static List<Message> messagesOf(OverAllState state) {
		return (List<Message>) state.value("messages").orElseThrow();
	}

	private static StreamingOutput<?> findBatchStreamingOutput(List<NodeOutput> outputs) {
		assertNotNull(outputs);
		NodeOutput match = outputs.stream()
				.filter(output -> "batch".equals(output.node()))
				.findFirst()
				.orElseThrow(() -> new AssertionError("Expected NodeOutput for node 'batch'"));
		return assertInstanceOf(StreamingOutput.class, match);
	}

	private static UserMessage user(String text, String id) {
		return UserMessage.builder().text(text).metadata(Map.of(MESSAGE_ID, id)).build();
	}

}
