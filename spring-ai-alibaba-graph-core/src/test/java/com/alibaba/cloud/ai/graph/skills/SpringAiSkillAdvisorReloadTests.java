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
package com.alibaba.cloud.ai.graph.skills;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.alibaba.cloud.ai.graph.skills.registry.classpath.ClasspathSkillRegistry;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpringAiSkillAdvisorReloadTests {

	@Test
	void twoCallsReuseAnEagerClasspathRegistry() {
		var registry = spy(ClasspathSkillRegistry.builder().classpathPath("skills").build());
		var client = client(SpringAiSkillAdvisor.builder().skillRegistry(registry).build());
		assertTrue(registry.get("sample-skill").isPresent());
		assertEquals("OK", client.prompt().user("First").call().content());
		assertEquals("OK", client.prompt().user("Second").call().content());
		verify(registry, never()).reload();
	}

	@Test
	void lazyLoadSharesOneLoadAcrossCallAndStream() {
		var registry = spy(ClasspathSkillRegistry.builder().classpathPath("skills").autoLoad(false).build());
		var client = client(SpringAiSkillAdvisor.builder().skillRegistry(registry).lazyLoad(true).build());
		verify(registry, never()).reload();
		assertFalse(registry.get("sample-skill").isPresent());
		assertEquals("OK", client.prompt().user("First").stream().content().blockFirst(Duration.ofSeconds(5)));
		assertTrue(registry.get("sample-skill").isPresent());
		assertEquals("OK", client.prompt().user("Second").call().content());
		verify(registry, times(1)).reload();
	}

	@Test
	void explicitAutoReloadTakesPrecedenceOverLazyLoad() {
		var registry = spy(ClasspathSkillRegistry.builder().classpathPath("skills").autoLoad(false).build());
		var client = client(SpringAiSkillAdvisor.builder().skillRegistry(registry).lazyLoad(true).autoReload(true).build());
		verify(registry, never()).reload();
		assertEquals("OK", client.prompt().user("First").call().content());
		assertEquals("OK", client.prompt().user("Second").stream().content().blockFirst(Duration.ofSeconds(5)));
		verify(registry, times(2)).reload();
	}

	@Test
	void concurrentFirstCallsShareOneLoad() throws Exception {
		var registry = spy(ClasspathSkillRegistry.builder().classpathPath("skills").autoLoad(false).build());
		var client = client(SpringAiSkillAdvisor.builder().skillRegistry(registry).lazyLoad(true).build());
		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch start = new CountDownLatch(1);
		var executor = Executors.newFixedThreadPool(2);
		try {
			Callable<String> call = () -> {
				ready.countDown();
				if (!start.await(5, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Requests did not start together");
				}
				return client.prompt().user("Concurrent").call().content();
			};
			var first = executor.submit(call);
			var second = executor.submit(call);
			assertTrue(ready.await(5, TimeUnit.SECONDS));
			start.countDown();
			assertEquals("OK", first.get(5, TimeUnit.SECONDS));
			assertEquals("OK", second.get(5, TimeUnit.SECONDS));
			verify(registry, times(1)).reload();
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void lazyLoadRetriesAfterFailure() {
		var registry = spy(ClasspathSkillRegistry.builder().classpathPath("skills").autoLoad(false).build());
		doThrow(new IllegalStateException("temporary")).doCallRealMethod().when(registry).reload();
		var client = client(SpringAiSkillAdvisor.builder().skillRegistry(registry).lazyLoad(true).build());
		assertThrows(IllegalStateException.class, () -> client.prompt().user("First").call().content());
		assertEquals("OK", client.prompt().user("Second").call().content());
		assertEquals("OK", client.prompt().user("Third").call().content());
		verify(registry, times(2)).reload();
	}

	private ChatClient client(SpringAiSkillAdvisor advisor) {
		ChatModel model = mock(ChatModel.class);
		when(model.getOptions()).thenReturn(ChatOptions.builder().build());
		var response = new ChatResponse(List.of(new Generation(new AssistantMessage("OK"))));
		when(model.call(any(Prompt.class))).thenReturn(response);
		when(model.stream(any(Prompt.class))).thenReturn(Flux.just(response));
		return ChatClient.builder(model).defaultAdvisors(advisor).build();
	}

}
