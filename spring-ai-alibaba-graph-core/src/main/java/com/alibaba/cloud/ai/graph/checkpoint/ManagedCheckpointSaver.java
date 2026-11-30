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

import com.alibaba.cloud.ai.graph.RunnableConfig;

/**
 * Optional saver capability for fenced executions and transactional checkpoint
 * storage. Implementations must provide an execution lease that fences writes.
 */
public interface ManagedCheckpointSaver extends BaseCheckpointSaver {

	/** Whether this saver instance has been configured for managed checkpoints. */
	default boolean managedCheckpointsEnabled() {
		return true;
	}

	/** Whether this execution needs a saver-managed lease. */
	default boolean requiresExecutionLease(RunnableConfig config) {
		return true;
	}

	@Override
	ExecutionLease acquireExecutionLease(RunnableConfig config) throws Exception;

	/**
	 * Binds the saver to the graph's configured blob store.
	 * @param blobStore the configured store, or null for inline checkpoints only
	 * @return the storage operations used by this graph
	 * @throws IllegalArgumentException when the store cannot participate in the saver's transactions
	 */
	CheckpointStorage checkpointStorage(CheckpointBlobStore blobStore);

}
