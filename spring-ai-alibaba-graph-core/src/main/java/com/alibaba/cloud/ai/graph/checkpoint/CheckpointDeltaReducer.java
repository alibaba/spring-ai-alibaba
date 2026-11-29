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

/**
 * A custom {@link KeyStrategy} whose inputs can be persisted and replayed in the
 * original order. Implementations must be deterministic and free of side effects,
 * with equivalent results after their state and inputs round-trip through the graph
 * state serializer. Keep the ID and version stable for existing checkpoints.
 */
public interface CheckpointDeltaReducer extends KeyStrategy {

	String checkpointReducerId();

	default int checkpointReducerVersion() {
		return 1;
	}

}
