/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.agent.interceptors;

import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.toolemulator.ToolEmulatorInterceptor;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

class ToolEmulatorInterceptorTest {

	private final ToolCallRequest request = ToolCallRequest.builder()
		.toolName("send_email")
		.toolCallId("call-1")
		.arguments("{}")
		.build();

	@Test
	void cancellationDoesNotExecuteTheRealTool() {
		var cancelled = new CancellationException("cancelled");
		assertCancelled(cancelled, cancelled);
	}

	@Test
	void wrappedCancellationDoesNotExecuteTheRealTool() {
		var cancelled = new CancellationException("cancelled");
		assertCancelled(new CompletionException(cancelled), cancelled);
	}

	private void assertCancelled(RuntimeException failure, CancellationException expected) {
		var interceptor = failingEmulator(failure);
		var thrown = assertThrows(CancellationException.class, () -> interceptor.interceptToolCall(request,
				ignored -> fail("Cancellation must not invoke the real tool")));
		assertSame(expected, thrown);
	}

	@Test
	void ordinaryEmulationFailureStillExecutesTheRealToolOnce() {
		var interceptor = failingEmulator(new IllegalStateException("model unavailable"));
		var calls = new AtomicInteger();
		var fallback = ToolCallResponse.of(request.getToolCallId(), request.getToolName(), "sent");
		var response = interceptor.interceptToolCall(request, actual -> {
			assertSame(request, actual);
			calls.incrementAndGet();
			return fallback;
		});
		assertEquals(1, calls.get());
		assertSame(fallback, response);
	}

	private static ToolEmulatorInterceptor failingEmulator(RuntimeException failure) {
		return ToolEmulatorInterceptor.builder().model(prompt -> {
			throw failure;
		}).build();
	}

}
