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

/**
 * Sandbox capability families exposed by this module.
 *
 * <p>The value matches the sandbox type understood by AgentScope Runtime and by the
 * "sandboxType" field used in MCP server configuration. Backends map these values onto
 * their own sandbox image or controller namespace.
 */
public enum SandboxType {

	/** Python and shell execution, plus MCP tool hosting. */
	BASE("base"),

	/** File system operations scoped to the sandbox workspace. */
	FILESYSTEM("filesystem"),

	/** Browser automation. */
	BROWSER("browser");

	private final String value;

	SandboxType(String value) {
		this.value = value;
	}

	public String value() {
		return this.value;
	}

	public static SandboxType fromValue(String value) {
		if (value == null || value.isBlank()) {
			return BASE;
		}
		for (SandboxType type : values()) {
			if (type.value.equalsIgnoreCase(value) || type.name().equalsIgnoreCase(value)) {
				return type;
			}
		}
		throw new IllegalArgumentException("Unsupported sandbox type: " + value);
	}

}
