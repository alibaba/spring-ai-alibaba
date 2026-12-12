/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.agent.durable;

import com.alibaba.cloud.ai.graph.OverAllState;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Optional;

/** Persisted as JSON in a replace-only graph channel. Status is an observation, never a lease. */
public record DurableTask(String namespace, String sessionId, String threadId, String definition,
		String requestId, String inputDigest, String turnId, Status status, long revision, boolean applied) {

	static final JsonMapper JSON = JsonMapper.builder().enable(JsonNodeFeature.WRITE_PROPERTIES_SORTED).build();

	public enum Status {
		QUEUED, RUNNING, WAITING, PAUSING, PAUSED, CANCELLING, SUCCEEDED, FAILED, CANCELLED, CONVERTED;

		public boolean terminal() {
			return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == CONVERTED;
		}
	}

	public static Optional<DurableTask> read(OverAllState state, String key) {
		return state.value(key).map(value -> JSON.readValue((String) value, DurableTask.class));
	}

	String encode() {
		return JSON.writeValueAsString(this);
	}

	ObjectNode target() {
		var target = JSON.createObjectNode().put("threadId", threadId);
		target.set("session", JSON.valueToTree(Map.of("namespace", namespace, "sessionId", sessionId)));
		return target;
	}

	void check(JsonNode receipt) {
		if (!target().equals(receipt.path("thread")) || !turnId.equals(receipt.path("turnId").asString())) {
			throw new DurableGateway.Failure("CONFLICT", "Durable reply belongs to another Turn", null);
		}
	}

	public JsonNode progress(DurableGateway gateway) {
		var progress = gateway.invoke("getTurnProgress", target().put("turnId", turnId));
		check(progress.path("turn"));
		return progress;
	}

	public JsonNode interactions(DurableGateway gateway) {
		return gateway.invoke("interactions", target().put("turnId", turnId));
	}

	public JsonNode respond(DurableGateway gateway, String commandId, String interactionId, JsonNode answer) {
		return control(gateway, "RESPOND", commandId, interactionId, answer);
	}

	public JsonNode signal(DurableGateway gateway, String commandId, String key, JsonNode value) {
		return control(gateway, "SIGNAL", commandId, key, value);
	}

	public JsonNode pause(DurableGateway gateway, String commandId) {
		return control(gateway, "PAUSE", commandId, null, null);
	}

	public JsonNode resume(DurableGateway gateway, String commandId) {
		return control(gateway, "RESUME", commandId, null, null);
	}

	public JsonNode cancel(DurableGateway gateway, String commandId) {
		return control(gateway, "CANCEL", commandId, null, null);
	}

	private JsonNode control(DurableGateway gateway, String kind, String commandId, String key, JsonNode value) {
		if (commandId == null || commandId.isBlank() || commandId.equals(requestId)) {
			throw new IllegalArgumentException("Provide a distinct, stable command ID");
		}
		var command = JSON.createObjectNode().put("turnId", turnId).put("requestId", commandId)
				.put("kind", kind).put("target", key).put("expectedRevision", kind.equals("RESUME") ? revision : 0);
		command.set("value", value);
		var payload = target();
		payload.set("command", command);
		var receipt = gateway.invoke("control", payload);
		if (!turnId.equals(receipt.path("turnId").asString()) || !commandId.equals(receipt.path("requestId").asString())) {
			throw new DurableGateway.Failure("UNAVAILABLE", "Unexpected command receipt, outcome unconfirmed", null);
		}
		return receipt;
	}

	public DurableTask observe(JsonNode turn) {
		check(turn);
		long nextRevision = turn.path("revision").asLong();
		if (nextRevision < revision) {
			throw new DurableGateway.Failure("UNAVAILABLE", "Stale Durable observation", null);
		}
		return new DurableTask(namespace, sessionId, threadId, definition, requestId, inputDigest, turnId,
				Status.valueOf(turn.path("status").asString()), nextRevision, applied);
	}

	DurableTask markApplied() {
		return new DurableTask(namespace, sessionId, threadId, definition, requestId, inputDigest, turnId,
				status, revision, true);
	}

}
