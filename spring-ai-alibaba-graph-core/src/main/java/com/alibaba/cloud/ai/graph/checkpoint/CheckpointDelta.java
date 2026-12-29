/*
 * Copyright 2025-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.checkpoint;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyResolver;
import com.alibaba.cloud.ai.graph.KeyStrategyRule;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.alibaba.cloud.ai.graph.state.AppenderChannel;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import org.springframework.ai.chat.messages.AbstractMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reducer registrations and the encoding of ordered inputs to one checkpoint. */
final class CheckpointDelta {

	static final int MAX_PARTS = 8;

	static final int MAX_BYTES = 1024 * 1024;

	private static final int MAX_WRITES_PER_PART = 1024;

	private static final Object NULL_VALUE = new Object();

	private final StateSerializer serializer;

	private final Map<String, ReducerId> enabled = new LinkedHashMap<>();

	private final Map<ReducerId, KeyStrategy> readers = new LinkedHashMap<>();

	CheckpointDelta(StateSerializer serializer, Set<String> keys, Map<String, KeyStrategy> strategies,
			List<KeyStrategyRule> rules, Set<CheckpointDeltaReducer> readOnlyReducers) {
		this.serializer = serializer;
		for (var strategy : List.of(new AppendStrategy(), new AppendStrategy(false), new MessageIdStrategy())) {
			readers.put(idOf(strategy), strategy);
		}
		strategies.values().stream().filter(CheckpointDeltaReducer.class::isInstance).forEach(this::register);
		rules.stream().map(KeyStrategyRule::strategy).filter(CheckpointDeltaReducer.class::isInstance)
			.forEach(this::register);
		readOnlyReducers.forEach(this::register);
		for (String key : keys) {
			var id = idOf(KeyStrategyResolver.resolve(strategies, rules, key));
			if (id == null) {
				throw new IllegalArgumentException("Checkpoint delta key '" + key + "' requires a replayable KeyStrategy");
			}
			enabled.put(key, id);
		}
	}

	private void register(KeyStrategy strategy) {
		var id = idOf(strategy);
		var previous = readers.putIfAbsent(id, strategy);
		if (previous != null && previous.getClass() != strategy.getClass()) {
			throw new IllegalArgumentException("Duplicate checkpoint delta reducer " + id);
		}
	}

	boolean tracks(String key) {
		return enabled.containsKey(key);
	}

	static boolean immutable(Object value) {
		return value == null || value instanceof String || value instanceof Integer || value instanceof Long
				|| value instanceof Boolean || value instanceof Double || value instanceof Float
				|| value instanceof Short || value instanceof Byte || value instanceof Character || value instanceof MessageType;
	}

	/**
	 * Records standard collection and message structure without serializing message
	 * text. Unknown mutable objects require a whole-value snapshot after exposure.
	 */
	static Object observe(Object value) {
		try {
			return observe(value, 32);
		}
		catch (RuntimeException ex) {
			return null;
		}
	}

	private static Object observe(Object value, int depth) {
		if (immutable(value)) {
			return value == null ? NULL_VALUE : value;
		}
		if (depth == 0) {
			return null;
		}
		if (value instanceof List<?> list) {
			var observed = new ArrayList<>(list.size());
			for (Object element : list) {
				var item = observe(element, depth - 1);
				if (item == null) {
					return null;
				}
				observed.add(item);
			}
			return observed;
		}
		if (value instanceof Map<?, ?> map) {
			var entries = new ArrayList<>(map.size());
			for (var entry : map.entrySet()) {
				var item = observe(entry.getValue(), depth - 1);
				if (!(entry.getKey() instanceof String key) || item == null) {
					return null;
				}
				entries.add(Map.entry(key, item));
			}
			return new ObservedMap(entries);
		}
		if (value instanceof AbstractMessage message && (value.getClass() == UserMessage.class
				|| value.getClass() == AssistantMessage.class || value.getClass() == SystemMessage.class
				|| value.getClass() == ToolResponseMessage.class)) {
			var parts = observe(message.getParts(), depth - 1);
			var metadata = observe(message.getMetadata(), depth - 1);
			return parts == null || metadata == null ? null : new ObservedMessage(value.getClass(), parts, metadata);
		}
		if (value instanceof MessagePart) {
			if (value instanceof TextPart || value instanceof ReasoningPart || value instanceof ToolCallPart) {
				return value;
			}
			if (value instanceof ToolResultPart result && observe(result.content(), depth - 1) != null) {
				return result;
			}
		}
		return null;
	}

	private record ObservedMap(List<?> entries) {
	}

	private record ObservedMessage(Class<?> type, Object parts, Object metadata) {
	}

	boolean hasWriters() {
		return !enabled.isEmpty();
	}

	ReducerId writer(String key) {
		return enabled.get(key);
	}

	KeyStrategy reader(String key, ReducerId id) {
		var strategy = readers.get(id);
		if (strategy == null) {
			throw new IllegalStateException("Unknown checkpoint delta reducer " + id + " for key '" + key + "'");
		}
		return strategy;
	}

	byte[] freeze(String key, KeyStrategy strategy, Object update) {
		var writer = enabled.get(key);
		if (writer == null || !writer.equals(idOf(strategy)) || update == null || update instanceof ReplaceAllWith<?>
				|| (isBuiltIn(strategy) && containsRemovalPredicate(update))) {
			return null;
		}
		try {
			return serializer.dataToBytes(CheckpointWrite.encode(Collections.singletonMap(key, update)));
		}
		catch (IOException | RuntimeException ex) {
			// A serializable result can still be checkpointed when an input cannot be replayed.
			return null;
		}
	}

	private static boolean containsRemovalPredicate(Object update) {
		if (update instanceof AppenderChannel.RemoveIdentifier<?>) {
			return true;
		}
		if (update instanceof Collection<?> items) {
			return items.stream().anyMatch(AppenderChannel.RemoveIdentifier.class::isInstance);
		}
		if (update instanceof Object[] items) {
			for (Object item : items) {
				if (item instanceof AppenderChannel.RemoveIdentifier<?>) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isBuiltIn(KeyStrategy strategy) {
		return strategy.getClass() == AppendStrategy.class || strategy.getClass() == MessageIdStrategy.class;
	}

	private static ReducerId idOf(KeyStrategy strategy) {
		if (strategy instanceof CheckpointDeltaReducer custom) {
			String id = custom.checkpointReducerId();
			if (id == null || id.isBlank()) {
				throw new IllegalArgumentException("Checkpoint delta reducer requires a non-blank ID");
			}
			return new ReducerId("custom/" + id, custom.checkpointReducerVersion());
		}
		if (strategy != null && strategy.getClass() == MessageIdStrategy.class) {
			return new ReducerId("messages-by-id", 1);
		}
		if (strategy != null && strategy.getClass() == AppendStrategy.class) {
			return new ReducerId(((AppendStrategy) strategy).allowsDuplicates() ? "append" : "append-distinct", 1);
		}
		return null;
	}

	record ReducerId(String name, int version) {

		ReducerId {
			if (name == null || name.isBlank() || version <= 0) {
				throw new IllegalArgumentException("Checkpoint delta reducer requires an ID and a positive version");
			}
		}

		static ReducerId from(Map<String, String> reference) {
			return new ReducerId(reference.get("reducerId"), Integer.parseInt(reference.get("reducerVersion")));
		}

	}

	record Pending(List<byte[]> writes, int bytes) {

		static final Pending EMPTY = new Pending(List.of(), 0);

		Pending append(byte[] write) {
			if (write == null || write.length > MAX_BYTES - bytes - Integer.BYTES || writes.size() == MAX_WRITES_PER_PART) {
				return null;
			}
			var next = new ArrayList<>(writes);
			next.add(write);
			return new Pending(List.copyOf(next), bytes + Integer.BYTES + write.length);
		}

		byte[] encode() {
			var buffer = ByteBuffer.allocate(bytes);
			writes.forEach(write -> buffer.putInt(write.length).put(write));
			return buffer.array();
		}

	}

	Object replay(String key, KeyStrategy strategy, Object value, byte[] segment) throws IOException, ClassNotFoundException {
		if (segment.length == 0 || segment.length > MAX_BYTES) {
			throw new IllegalStateException("Invalid checkpoint delta segment for key '" + key + "'");
		}
		var input = ByteBuffer.wrap(segment);
		int count = 0;
		while (input.hasRemaining()) {
			int length = input.remaining() >= Integer.BYTES ? input.getInt() : 0;
			if (length <= 0 || length > input.remaining() || ++count > MAX_WRITES_PER_PART) {
				throw new IllegalStateException("Invalid checkpoint delta input for key '" + key + "'");
			}
			byte[] write = new byte[length];
			input.get(write);
			var update = CheckpointWrite.decode(serializer.dataFromBytes(write));
			if (update.size() != 1 || !update.containsKey(key)) {
				throw new IllegalStateException("Unexpected checkpoint delta key '" + key + "'");
			}
			value = strategy.apply(value, update.get(key));
		}
		return value;
	}

}
