/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.alibaba.cloud.ai.sandbox.spi;

import java.util.Map;

/**
 * Normalized MCP tool discovery result.
 *
 * <p>This is the contract between backend-specific discovery payloads and the tool callback
 * factory. Backends or the discovery normalizer convert their wire format into this record
 * so callbacks never inspect raw discovery maps.
 *
 * @param name model-visible tool name and wire name used for
 *     {@link SandboxSession#callTool(String, Map)}
 * @param description tool description; empty when absent
 * @param inputSchema JSON Schema describing the tool arguments; never {@code null}
 */
public record SandboxToolDiscovery(String name, String description, Map<String, Object> inputSchema) {

	public SandboxToolDiscovery {
		description = description == null ? "" : description;
		inputSchema = inputSchema == null ? Map.of() : inputSchema;
	}

}
