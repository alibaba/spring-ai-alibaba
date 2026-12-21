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
 * <p>Lifecycle: the default constructor creates and starts a service. The explicit
 * constructor wraps an existing service in the {@code NEW} state, so callers must invoke
 * {@link #start()} before {@link #open}. {@link #cleanup()} transitions the backend to
 * {@code CLOSED}; it is idempotent, and calling {@link #start()} or {@link #open()} after
 * cleanup fails fast. A closed backend cannot be restarted; create a new backend instead.
 *
 * <p>For production, construct a {@link SandboxService} with an explicit
 * {@link ManagerConfig} (for example a remote {@code baseUrl}) and pass it in, and treat
 * the service as an application-scoped singleton with explicit start and cleanup.
 */
public class RuntimeSandboxBackend implements SandboxBackend {

	private enum State {

		NEW, STARTED, CLOSED

	}

	private final SandboxService service;

	private final boolean ownsService;

	private State state = State.NEW;

	/** Create and start a default Docker-backed runtime service. */
	public RuntimeSandboxBackend() {
		this(new SandboxService(ManagerConfig.builder().build()), true);
		start();
	}

	/**
	 * Wrap an existing runtime service. The backend starts in the {@code NEW} state; call
	 * {@link #start()} before opening sessions. The caller owns its lifecycle unless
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
	 * @throws IllegalStateException if the backend has been closed
	 */
	public synchronized void start() {
		if (this.state == State.CLOSED) {
			throw new IllegalStateException("Sandbox backend has been closed and cannot be restarted");
		}
		if (this.state == State.STARTED) {
			return;
		}
		this.service.start();
		this.state = State.STARTED;
	}

	@Override
	public synchronized SandboxSession open(String userId, String sessionId, SandboxType type) {
		if (this.state == State.CLOSED) {
			throw new IllegalStateException("Sandbox backend has been closed");
		}
		if (this.state == State.NEW) {
			throw new IllegalStateException("Sandbox backend has not been started; call start() first");
		}
		return new RuntimeSandboxSession(this.service, userId, sessionId, type);
	}

	@Override
	public synchronized void cleanup() {
		State previous = this.state;
		this.state = State.CLOSED;
		if (previous == State.STARTED && this.ownsService) {
			this.service.cleanupAllSandboxes();
		}
	}

	/** Expose the underlying service for callers that need runtime-specific features. */
	public SandboxService service() {
		return this.service;
	}

}
