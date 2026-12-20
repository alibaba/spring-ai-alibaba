/*
 * Copyright 2025-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.agent.context.internal;

import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.model.ChatResponse;

/** Selects summary text that can replace conversation history. */
public final class SummaryGeneration {

	private SummaryGeneration() {
	}

	public static @Nullable String text(@Nullable ChatResponse response) {
		var result = response == null ? null : response.getResult();
		if (result == null || result.getOutput() == null || result.getOutput().hasToolCalls()) {
			return null;
		}
		// A non-final generation can still contain text.
		return switch (result.getMetadata().getFinishReasonCategory()) {
			case TRUNCATED, FILTERED, TOOL_CALL -> null;
			case COMPLETED, OTHER, UNSPECIFIED -> result.getOutput().getText();
		};
	}

}
