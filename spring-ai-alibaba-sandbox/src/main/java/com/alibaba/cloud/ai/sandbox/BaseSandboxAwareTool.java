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

package com.alibaba.cloud.ai.sandbox;

import com.alibaba.cloud.ai.sandbox.spi.SandboxSession;
import com.alibaba.cloud.ai.sandbox.spi.SandboxToolSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Base class for sandbox tool callbacks.
 *
 * <p>A tool holds immutable metadata ({@link SandboxToolSchema}) and a mutable
 * {@link SandboxSession} binding, mirroring the previous runtime tool behaviour without
 * exposing runtime classes.
 */
public abstract class BaseSandboxAwareTool<Req, Res> implements SandboxAwareTool<Req, Res> {

	public static Logger logger = LoggerFactory.getLogger(BaseSandboxAwareTool.class);

	protected final SandboxToolSchema schema;

	protected SandboxSession session;

	protected BaseSandboxAwareTool(SandboxToolSchema schema) {
		this.schema = Objects.requireNonNull(schema, "schema must not be null");
	}

	@Override
	public SandboxSession getSession() {
		return this.session;
	}

	@Override
	public void setSession(SandboxSession session) {
		this.session = session;
	}

	@Override
	public SandboxToolSchema getSchema() {
		return this.schema;
	}

	/**
	 * Bind a session and return this tool, for fluent configuration.
	 * @param session sandbox session
	 * @return this tool
	 */
	public BaseSandboxAwareTool<Req, Res> withSession(SandboxSession session) {
		setSession(session);
		return this;
	}

	protected SandboxSession requireSession() {
		if (this.session == null) {
			throw new IllegalStateException(this.schema.name() + " has no sandbox session bound");
		}
		return this.session;
	}

	/**
	 * Invoke the bound sandbox session and convert execution failures into tool error
	 * text, keeping the previous behaviour where a failed sandbox call is reported to the
	 * model rather than crashing the tool callback. Misconfiguration such as an unbound
	 * session is not converted and fails fast with {@link IllegalStateException}.
	 * @param arguments tool arguments
	 * @return sandbox result or error text
	 */
	protected String call(java.util.Map<String, Object> arguments) {
		SandboxSession boundSession = requireSession();
		try {
			return boundSession.callTool(this.schema.wireName(),
					arguments == null ? java.util.Map.of() : arguments);
		}
		catch (RuntimeException ex) {
			logger.error("{} failed: {}", this.schema.name(), ex.getMessage());
			return this.schema.name() + " Error: " + ex.getMessage();
		}
	}

	/**
	 * Build the Spring AI callback for this tool using its schema metadata.
	 * @param inputType request record type used to deserialize tool arguments
	 * @return tool callback
	 */
	protected RuntimeFunctionToolCallback<?, ?> buildTool(Class<?> inputType) {
		return RuntimeFunctionToolCallback.builder(this.schema.name(), this)
			.description(this.schema.description())
			.inputSchema(this.schema.inputSchema())
			.inputType(inputType)
			.toolMetadata(ToolMetadata.builder().returnDirect(false).build())
			.build();
	}

	/**
	 * Assemble sandbox tool arguments from alternating key/value pairs, omitting
	 * {@code null} values to match the wire behaviour of the sandbox tool servers.
	 * @param keyValues alternating key and value
	 * @return ordered argument map
	 */
	protected static Map<String, Object> arguments(Object... keyValues) {
		if (keyValues.length % 2 != 0) {
			throw new IllegalArgumentException("arguments require key/value pairs");
		}
		Map<String, Object> arguments = new LinkedHashMap<>();
		for (int i = 0; i < keyValues.length; i += 2) {
			String key = Objects.toString(keyValues[i], null);
			if (key == null) {
				throw new IllegalArgumentException("argument key must not be null");
			}
			Object value = keyValues[i + 1];
			if (value != null) {
				arguments.put(key, value);
			}
		}
		return arguments;
	}

}
