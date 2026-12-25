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
 * Control plane contract that opens isolated {@link SandboxSession} instances.
 *
 * <p>Backends own sandbox lifecycle. A session is bound to one user/session isolation
 * boundary; mutually untrusted workloads must not reuse the same user and session
 * identifiers. Callers must close sessions they own; backend-level cleanup should be
 * invoked at application shutdown.
 */
public interface SandboxBackend extends AutoCloseable {

	/**
	 * Open a sandbox session for the given isolation identifiers.
	 * @param userId end user identifier
	 * @param sessionId conversation or task session identifier
	 * @param type capability family
	 * @return a session handle
	 */
	SandboxSession open(String userId, String sessionId, SandboxType type);

	/** Release backend-level resources such as cached containers. */
	default void cleanup() {
	}

	@Override
	default void close() {
		cleanup();
	}

}
