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

import tools.jackson.databind.JsonNode;

/** User operations only. An unconfirmed write must be retried with the original identity. */
@FunctionalInterface
public interface DurableGateway {

	JsonNode invoke(String operation, JsonNode payload);

	final class Failure extends RuntimeException {

		private final String code;

		public Failure(String code, String message, Throwable cause) {
			super(message, cause);
			this.code = code;
		}

		public String code() {
			return this.code;
		}

	}

}
