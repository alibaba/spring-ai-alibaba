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

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointDeltaReducer;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;

import org.springframework.ai.chat.messages.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Appends messages while handling a nested flow that returns the parent's full message
 * history.
 *
 * <p>
 * A nested flow receives the parent's state and writes its full state back. Appending that
 * full history would duplicate the parent's messages. When the incoming list already starts
 * with the previous list, this strategy appends only the new suffix. Repeated user messages
 * are still preserved because they are new entries, not a full-history snapshot.
 * </p>
 *
 * <p>
 * Extends {@link MessageIdStrategy} so messageId-based in-place replacement and
 * {@code RemoveMessage} deletion keep working; the snapshot trimming runs before the
 * inherited strategy sees the value.
 * </p>
 */
public class MessageAppendStrategy extends MessageIdStrategy implements CheckpointDeltaReducer {

	/**
	 * Stable reducer id: checkpoint deltas persist this string, so it must not change
	 * for an existing checkpoint.
	 */
	public static final String REDUCER_ID = "flow-message-append";

	public MessageAppendStrategy() {
	}

	@Override
	public String checkpointReducerId() {
		return REDUCER_ID;
	}

	@Override
	public Object apply(Object oldValue, Object newValue) {
		final Object previous = oldValue instanceof Optional<?> optional ? optional.orElse(null) : oldValue;
		if (previous instanceof List<?> oldList && newValue instanceof List<?> newList
				&& newList.size() >= oldList.size() && startsWithSameMessages(newList, oldList)) {
			if (newList.size() == oldList.size()) {
				return oldValue;
			}
			newValue = new ArrayList<>(newList.subList(oldList.size(), newList.size()));
		}
		return super.apply(previous, newValue);
	}

	/**
	 * Checks the prefix by object identity, falling back to a stable {@code messageId}.
	 * <p>
	 * Identity alone covers a live session, where the parent hands its own instances to
	 * the nested flow. After a checkpoint round-trip the instances are rebuilt, so only
	 * the id still links the entries; without that fallback, replaying a recorded
	 * snapshot would append the whole history again.
	 * </p>
	 * <p>
	 * Content is deliberately not compared: identical content can be a legitimate new
	 * turn, and a content-based prefix test would drop it.
	 * </p>
	 */
	private static boolean startsWithSameMessages(List<?> newList, List<?> oldList) {
		for (int i = 0; i < oldList.size(); i++) {
			if (!isSameMessage(newList.get(i), oldList.get(i))) {
				return false;
			}
		}
		return true;
	}

	private static boolean isSameMessage(Object left, Object right) {
		if (left == right) {
			return true;
		}
		if (left instanceof Message leftMessage && right instanceof Message rightMessage) {
			Object leftId = leftMessage.getMetadata().get(MESSAGE_ID);
			Object rightId = rightMessage.getMetadata().get(MESSAGE_ID);
			return leftId instanceof String id && !id.isBlank() && id.equals(rightId);
		}
		return false;
	}

}
