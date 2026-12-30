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
package com.alibaba.cloud.ai.graph.internal.node;

import java.util.Map;

/**
 * Carries the cost of a failed action across retries. Only terminal writes are
 * checkpointed, never the exception or the invocation-local retry context.
 */
public final class DeferredNodeFailure extends RuntimeException {

	private final Map<String, Object> retryContext;

	private final Map<String, Object> terminalWrites;

	public DeferredNodeFailure(RuntimeException cause, Map<String, Object> retryContext,
			Map<String, Object> terminalWrites) {
		this((Exception) cause, retryContext, terminalWrites);
	}

	public DeferredNodeFailure(Exception cause, Map<String, Object> retryContext,
			Map<String, Object> terminalWrites) {
		super(cause.getMessage(), cause, false, false);
		this.retryContext = retryContext;
		this.terminalWrites = terminalWrites;
	}

	public Map<String, Object> retryContext() {
		return retryContext;
	}

	public Map<String, Object> terminalWrites() {
		return terminalWrites;
	}

}
