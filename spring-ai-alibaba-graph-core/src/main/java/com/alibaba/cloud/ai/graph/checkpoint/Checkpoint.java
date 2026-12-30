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

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyRule;
import com.alibaba.cloud.ai.graph.GraphRunnerContext;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.alibaba.cloud.ai.graph.utils.SerializationUtils;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

public class Checkpoint {

	private static final String STORAGE_FORMAT_KEY = "__spring_ai_alibaba_checkpoint_format__";

	private static final String STORAGE_FORMAT_V1 = "checkpoint-v1";

	// Bare state starts with the Java object stream header (0xACED).
	private static final byte VERSIONED_STATE_PREFIX = 1;

	private final String id;

	private final Map<String, Object> state;

	private final String nodeId;

	private final String nextNodeId;

	private final Map<String, Object> runtimeData;

	private final Map<String, Map<String, String>> externalValues;

	private final boolean externalFormat;

	private transient long storageRevision = -1;

	private transient CheckpointBlobStore.Reader blobReader;

	@JsonCreator
	private Checkpoint(@JsonProperty("id") String id, @JsonProperty("state") Map<String, Object> state,
			@JsonProperty("nodeId") String nodeId, @JsonProperty("nextNodeId") String nextNodeId,
			@JsonProperty("runtimeData") Map<String, Object> runtimeData,
			@JsonProperty("externalValues") Map<String, Map<String, String>> externalValues,
			@JsonProperty("externalFormat") boolean externalFormat) {

		this.id = requireNonNull(id, "id cannot be null");
		this.state = requireNonNull(state, "state cannot be null");
		this.nodeId = requireNonNull(nodeId, "nodeId cannot be null");
		this.nextNodeId = requireNonNull(nextNodeId, "Checkpoint.nextNodeId cannot be null");
		this.runtimeData = runtimeData == null ? Map.of() : Map.copyOf(runtimeData);
		this.externalValues = externalValues == null ? Map.of() : Map.copyOf(externalValues);
		this.externalFormat = externalFormat || !this.externalValues.isEmpty();

	}

	/**
	 * create a copy of given checkpoint with a new id
	 * @param checkpoint value from which copy is created
	 * @return new copy with different id
	 */
	public static Checkpoint copyOf(Checkpoint checkpoint) {
		requireNonNull(checkpoint, "checkpoint cannot be null");
		return new Checkpoint(UUID.randomUUID().toString(), SerializationUtils.deepCopyMap(checkpoint.state),
				checkpoint.nodeId, checkpoint.nextNodeId, Map.of(), checkpoint.externalValues, checkpoint.externalFormat)
				.withStorageMetadata(checkpoint.storageRevision, checkpoint.blobReader);
	}

	public static Builder builder() {
		return new Builder();
	}

	public String getId() {
		return id;
	}

	public Map<String, Object> getState() {
		return state;
	}

	public String getNodeId() {
		return nodeId;
	}

	public String getNextNodeId() {
		return nextNodeId;
	}

	@JsonProperty("runtimeData")
	public Map<String, Object> runtimeData() {
		return runtimeData;
	}

	public Checkpoint withRuntimeData(Map<String, Object> data) {
		return withStoredState(state, data, externalValues, externalFormat);
	}

	@JsonProperty("externalValues")
	public Map<String, Map<String, String>> externalValues() {
		return externalValues;
	}

	@JsonProperty("externalFormat")
	public boolean hasExternalFormat() {
		return externalFormat;
	}

	public Checkpoint withStoredState(Map<String, Object> values, Map<String, Object> runtime,
			Map<String, Map<String, String>> references, boolean externalFormat) {
		return new Checkpoint(id, values, nodeId, nextNodeId, runtime, references, externalFormat)
			.withStorageMetadata(storageRevision, blobReader);
	}

	public Checkpoint withStorageMetadata(long revision, CheckpointBlobStore.Reader reader) {
		this.storageRevision = revision;
		this.blobReader = reader;
		return this;
	}

	public long storageRevision() {
		return storageRevision;
	}

	public CheckpointBlobStore.Reader blobReader() {
		return blobReader;
	}

	/** Encodes the single versioned format. Published legacy payloads remain readable. */
	public Map<String, Object> stateForStorage() {
		return Map.of(STORAGE_FORMAT_KEY, STORAGE_FORMAT_V1, "state", state, "runtimeData", runtimeData,
				"externalValues", externalValues);
	}

	/** Returns state representable by the published 2.1.0.0 checkpoint format. */
	public Map<String, Object> bareStateForStorage() {
		if (hasExternalFormat() || !GraphRunnerContext.canWriteBareCheckpoint(runtimeData)) {
			throw new IllegalStateException("This checkpoint requires checkpoint-v1. Complete the format cutover first.");
		}
		return state;
	}

	public byte[] stateBytesForStorage(StateSerializer serializer) throws IOException {
		var payload = serializer.dataToBytes(stateForStorage());
		var framed = new byte[payload.length + 1];
		framed[0] = VERSIONED_STATE_PREFIX;
		System.arraycopy(payload, 0, framed, 1, payload.length);
		return framed;
	}

	public Checkpoint updateState(Map<String, Object> values, Map<String, KeyStrategy> channels) {
		return updateState(values, channels, KeyStrategyRule.NONE);
	}

	public Checkpoint updateState(Map<String, Object> values, Map<String, KeyStrategy> channels,
			List<KeyStrategyRule> rules) {
		if (externalFormat) {
			throw new IllegalStateException("Resolve external checkpoint state before applying updates");
		}
		return new Checkpoint(this.id, OverAllState.updateState(this.state, values, channels, rules), this.nodeId,
				this.nextNodeId, Map.of(), this.externalValues, this.externalFormat)
				.withStorageMetadata(storageRevision, blobReader);
	}

	@Override
	public String toString() {
		return format("Checkpoint{ id=%s, nodeId=%s, nextNodeId=%s, state=%s }", id, nodeId, nextNodeId, state);
	}

	public static class Builder {

		private String id = UUID.randomUUID().toString();

		private Map<String, Object> state = null;

		private String nodeId = null;

		private String nextNodeId = null;

		private Map<String, Object> runtimeData = Map.of();

		private Map<String, Map<String, String>> externalValues = Map.of();

		private boolean externalFormat;

		public Builder id(String id) {
			this.id = id;
			return this;
		}

		public Builder state(OverAllState state) {
			this.state = state.data();
			return this;
		}

		public Builder state(Map<String, Object> state) {
			this.state = state;
			return this;
		}

		public Builder stateFromBytes(StateSerializer serializer, byte[] payload)
				throws IOException, ClassNotFoundException {
			if (payload.length > 0 && payload[0] == VERSIONED_STATE_PREFIX) {
				return stateFromVersionedStorage(serializer.dataFromBytes(Arrays.copyOfRange(payload, 1, payload.length)));
			}
			return state(serializer.dataFromBytes(payload));
		}

		/** Decodes a record identified as versioned by its storage metadata. */
		@SuppressWarnings("unchecked")
		public Builder stateFromVersionedStorage(Map<String, Object> payload) {
			if (!STORAGE_FORMAT_V1.equals(payload.get(STORAGE_FORMAT_KEY))
					|| !(payload.get("state") instanceof Map<?, ?> data)
					|| !(payload.get("runtimeData") instanceof Map<?, ?> runtime)
					|| !(payload.get("externalValues") instanceof Map<?, ?> references)) {
				throw new IllegalStateException("Invalid checkpoint-v1 payload");
			}
			this.state = (Map<String, Object>) data;
			this.runtimeData = (Map<String, Object>) runtime;
			this.externalValues = (Map<String, Map<String, String>>) references;
			this.externalFormat = !externalValues.isEmpty() || CheckpointBlobs.hasTaskReferences(runtimeData);
			return this;
		}

		public Builder nodeId(String nodeId) {
			this.nodeId = nodeId;
			return this;
		}

		public Builder nextNodeId(String nextNodeId) {
			this.nextNodeId = nextNodeId;
			return this;
		}

		public Checkpoint build() {
			return new Checkpoint(id, state, nodeId, nextNodeId, runtimeData, externalValues, externalFormat);
		}

	}

}
