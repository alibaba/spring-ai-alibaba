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

/**
 * Stores immutable checkpoint bodies. The same namespace and version must resolve
 * to the same bytes across all workers using a checkpoint store.
 */
public interface CheckpointBlobStore {

	String namespace();

	/** Whether the store requires a compatible transactional saver. */
	default boolean requiresManagedSaver() {
		return false;
	}

	/** Persists the body before returning. Repeating a write must be safe. */
	void putIfAbsent(String version, byte[] body);

	/** Returns the body or throws if the version is unavailable. */
	byte[] get(String version);

	@FunctionalInterface
	interface Reader {

		byte[] get(String version);

	}

}
