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

package com.alibaba.cloud.ai.sandbox.runtime;

import com.alibaba.cloud.ai.sandbox.spi.SandboxSession;
import com.alibaba.cloud.ai.sandbox.spi.SandboxType;
import io.agentscope.runtime.sandbox.box.BaseSandbox;
import io.agentscope.runtime.sandbox.box.BrowserSandbox;
import io.agentscope.runtime.sandbox.box.FilesystemSandbox;
import io.agentscope.runtime.sandbox.box.Sandbox;
import io.agentscope.runtime.sandbox.manager.SandboxService;

import java.util.Map;

/**
 * {@link SandboxSession} backed by AgentScope Runtime 1.0.2 sandbox objects.
 *
 * <p>This is one of the few runtime adapters that touch {@code io.agentscope.runtime.*}
 * types. Tool callbacks in this module depend solely on the SPI, so a different backend
 * can replace this class without touching tools, {@code ToolkitInit}, or agent code.
 */
final class RuntimeSandboxSession implements SandboxSession {

	private final Sandbox sandbox;

	private final SandboxType type;

	RuntimeSandboxSession(SandboxService service, String userId, String sessionId, SandboxType type) {
		this.type = type;
		this.sandbox = switch (type) {
			case BASE -> new BaseSandbox(service, userId, sessionId);
			case FILESYSTEM -> new FilesystemSandbox(service, userId, sessionId);
			case BROWSER -> new BrowserSandbox(service, userId, sessionId);
		};
	}

	@Override
	public SandboxType type() {
		return this.type;
	}

	@Override
	public synchronized String callTool(String name, Map<String, Object> arguments) {
		return this.sandbox.callTool(name, arguments);
	}

	@Override
	public synchronized Map<String, Object> addMcpServers(Map<String, Object> serverConfigs, boolean overwrite) {
		return this.sandbox.addMcpServers(serverConfigs, overwrite);
	}

	@Override
	public synchronized Map<String, Object> listTools(String toolType) {
		return this.sandbox.listTools(toolType);
	}

	@Override
	public synchronized void close() {
		this.sandbox.close();
	}

}
