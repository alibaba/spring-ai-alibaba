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
package com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue;

import java.time.Duration;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Transactional body storage bound to a local saver by its checkpointBlobStore factory.
 */
public final class LocalCheckpointBlobStore extends KeyValueCheckpointBlobStore {

	LocalCheckpointBlobStore(LocalCheckpointDatabase database, String namespace) {
		super(database, namespace);
	}

	LocalCheckpointBlobStore(LocalCheckpointDatabase database, String namespace, MeterRegistry meters,
			Duration snapshotLifetime) {
		super(database, namespace, meters, snapshotLifetime);
	}

}
