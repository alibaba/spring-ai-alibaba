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
package com.alibaba.cloud.ai.graph.checkpoint;

import com.alibaba.cloud.ai.graph.RunnableConfig;

import java.util.Map;
import java.util.Optional;

/** Identifies the specific child checkpoint that caused its parent to pause. */
public record ChildCheckpoint(String threadId, String checkpointId, boolean retainedByParent) {

	public static final String KEY = "_graph_child_checkpoint_";

	public static final String SAVER_KEY = "_graph_child_checkpoint_saver_";

	public Map<String, Object> encode() {
		return Map.of("threadId", threadId, "checkpointId", checkpointId, "retainedByParent", retainedByParent);
	}

	public static Optional<ChildCheckpoint> decode(Object value) {
		if (value instanceof Map<?, ?> data && data.get("threadId") instanceof String thread
				&& data.get("checkpointId") instanceof String checkpoint) {
			return Optional.of(new ChildCheckpoint(thread, checkpoint, Boolean.TRUE.equals(data.get("retainedByParent"))));
		}
		return Optional.empty();
	}

	public RunnableConfig select(RunnableConfig config) {
		return RunnableConfig.builder(config).threadId(threadId).checkPointId(checkpointId).build();
	}

}
