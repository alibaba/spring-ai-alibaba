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

import com.alibaba.cloud.ai.sandbox.spi.SandboxBackend;
import com.alibaba.cloud.ai.sandbox.spi.SandboxSession;
import com.alibaba.cloud.ai.sandbox.spi.SandboxType;
import io.agentscope.runtime.sandbox.manager.ManagerConfig;
import io.agentscope.runtime.sandbox.manager.SandboxService;

/**
 * {@link SandboxBackend} backed by AgentScope Runtime 1.0.2 {@link SandboxService}.
 *
 * <p>The bundled backend starts a Docker-backed sandbox service. It is intentionally the
 * only place that constructs {@link SandboxService}, which keeps the deprecated runtime
 * dependency confined to one adapter class.
 *
 * <p>For production, construct a {@link SandboxService} with an explicit
 * {@link ManagerConfig} (for example a remote {@code baseUrl}) and pass it in, and treat
 * the service as an application-scoped singleton with explicit start and cleanup.
 */
public class RuntimeSandboxBackend implements SandboxBackend {

	private final SandboxService service;

	private final boolean ownsService;

	private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();

	/** Create and start a default Docker-backed runtime service. */
	public RuntimeSandboxBackend() {
		this(new SandboxService(ManagerConfig.builder().build()), true);
		start();
	}

	/**
	 * Wrap an existing runtime service. The caller owns its lifecycle unless
	 * {@code ownsService} is set.
	 * @param service runtime sandbox service
	 * @param ownsService whether {@link #cleanup()} should clean up this service
	 */
	public RuntimeSandboxBackend(SandboxService service, boolean ownsService) {
		this.service = service;
		this.ownsService = ownsService;
	}

	/**
	 * Start the underlying service once. Safe to call repeatedly, for example from a
	 * Spring {@code initMethod} when the default constructor already started it.
	 */
	public void start() {
		if (this.started.compareAndSet(false, true)) {
			this.service.start();
		}
	}

	@Override
	public SandboxSession open(String userId, String sessionId, SandboxType type) {
		return new RuntimeSandboxSession(this.service, userId, sessionId, type);
	}

	@Override
	public void cleanup() {
		if (this.ownsService) {
			this.service.cleanupAllSandboxes();
		}
	}

	/** Expose the underlying service for callers that need runtime-specific features. */
	public SandboxService service() {
		return this.service;
	}

}
