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

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Objects;

/** Optional binding. Neither the graph nor the HTTP transport owns the runtime lifecycle. */
public final class EmbeddedDurable implements DurableGateway {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private final DurableRuntime runtime;

	public EmbeddedDurable(DurableRuntime runtime) {
		this.runtime = Objects.requireNonNull(runtime);
	}

	@Override
	public JsonNode invoke(String operation, JsonNode payload) {
		try {
			var request = new DurableProtocol.Request(DurableProtocol.VERSION, operation,
					DurableJson.parse(payload.toString()));
			return JSON.readTree(this.runtime.invoke(request).toString());
		}
		catch (LinkageError ex) {
			// Linkage errors are fatal to Reactor and would leave the parent future pending.
			if (ex.getMessage() != null && ex.getMessage().contains("com.networknt.schema.")) {
				throw new IllegalStateException("Incompatible Durable schema validator. Embedded AgentScope "
						+ "2.1.0-beta2 requires json-schema-validator 2.0.0. Use DurableHttpGateway with Spring AI validation.", ex);
			}
			throw new IllegalStateException("Failed to invoke Durable operation " + operation, ex);
		}
		catch (DurableException ex) {
			throw new Failure(ex.code().name(), ex.getMessage(), ex);
		}
	}

}
