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
package com.alibaba.cloud.ai.graph.agent.tools;

import java.lang.reflect.Field;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.github.benmanes.caffeine.cache.Cache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebFetchToolTest {

	private WebFetchTool webFetchTool;

	@BeforeEach
	void setUp() {
		ChatModel chatModel = mock(ChatModel.class);
		ChatResponse mockResponse = new ChatResponse(
				List.of(new Generation(new AssistantMessage("Mocked summary"))));
		when(chatModel.call(any(Prompt.class))).thenReturn(mockResponse);

		ChatClient chatClient = ChatClient.builder(chatModel).build();
		webFetchTool = WebFetchTool.builder(chatClient)
			.maxContentLength(100_000)
			.maxCacheSize(100)
			.maxRetries(1)
			.buildWebFetchTool();
	}

	@Test
	void testEmptyUrlReturnsError() {
		String result = webFetchTool.apply(new WebFetchTool.Request("", "Summarize"), new ToolContext(Collections.emptyMap()));
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("URL cannot be empty"));
	}

	@Test
	void testBlankUrlReturnsError() {
		String result = webFetchTool.apply(new WebFetchTool.Request("   ", "Summarize"), new ToolContext(Collections.emptyMap()));
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("URL cannot be empty"));
	}

	@Test
	void testInvalidUrlFormatReturnsError() {
		String result = webFetchTool.apply(new WebFetchTool.Request("not-a-valid-url", "Summarize"),
				new ToolContext(Collections.emptyMap()));
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("Invalid URL"));
	}

	@Test
	void testInvalidUrlMissingSchemeReturnsError() {
		String result = webFetchTool.apply(new WebFetchTool.Request("example.com/path", "Summarize"),
				new ToolContext(Collections.emptyMap()));
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("Invalid URL"));
	}

	@Test
	void testNullPromptReturnsError() {
		String result = webFetchTool.apply(new WebFetchTool.Request("https://localhost:1", null),
				new ToolContext(Collections.emptyMap()));
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("Prompt cannot be empty or null"));
	}

	@Test
	void testEmptyPromptReturnsError() {
		String result = webFetchTool.apply(new WebFetchTool.Request("https://localhost:1", ""),
				new ToolContext(Collections.emptyMap()));
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("Prompt cannot be empty or null"));
	}

	@Test
	void testBlankPromptReturnsError() {
		String result = webFetchTool.apply(new WebFetchTool.Request("https://localhost:1", "   "),
				new ToolContext(Collections.emptyMap()));
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("Prompt cannot be empty or null"));
	}

	@Test
	void testToolCallbackReturnsErrorForNullPrompt() {
		ToolCallback toolCallback = WebFetchTool.builder(ChatClient.builder(mock(ChatModel.class)).build()).build();
		String result = toolCallback.call("{\"url\":\"https://localhost:1\",\"prompt\":null}",
				new ToolContext(Collections.emptyMap()));
		assertTrue(result.contains("Error: Prompt cannot be empty or null"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void testValidPromptUsesCache() throws Exception {
		String url = "https://example.com";
		String prompt = "Summarize";
		String expected = "Cached summary";
		Field cacheField = WebFetchTool.class.getDeclaredField("urlCache");
		cacheField.setAccessible(true);
		Cache<String, String> cache = (Cache<String, String>) cacheField.get(webFetchTool);
		cache.put(url + "::prompt::" + prompt.hashCode(), expected);

		String result = webFetchTool.apply(new WebFetchTool.Request(url, prompt),
				new ToolContext(Collections.emptyMap()));
		assertEquals(expected, result);
	}

	@Test
	@SuppressWarnings("unchecked")
	void testCacheRespectsMaxCacheSize() throws Exception {
		int maxCacheSize = 10;
		ChatModel chatModel = mock(ChatModel.class);
		ChatClient chatClient = ChatClient.builder(chatModel).build();
		WebFetchTool tool = WebFetchTool.builder(chatClient).maxCacheSize(maxCacheSize).buildWebFetchTool();

		Field cacheField = WebFetchTool.class.getDeclaredField("urlCache");
		cacheField.setAccessible(true);
		Cache<String, String> cache = (Cache<String, String>) cacheField.get(tool);

		for (int i = 0; i < maxCacheSize * 10; i++) {
			cache.put("https://example.com/" + i + "::prompt::0", "content-" + i);
		}
		cache.cleanUp();

		assertTrue(cache.estimatedSize() <= maxCacheSize,
				"cache size " + cache.estimatedSize() + " must not exceed maxCacheSize " + maxCacheSize);
	}

	@Test
	void testBuilderBuildsToolCallback() {
		ChatModel chatModel = mock(ChatModel.class);
		ChatClient chatClient = ChatClient.builder(chatModel).build();
		var toolCallback = WebFetchTool.builder(chatClient).build();
		assertNotNull(toolCallback);
	}

	@Test
	@SuppressWarnings("unchecked")
	void testSummarizationExceptionIsNotCachedAndSubsequentCallRecovers() throws Exception {
		ChatModel chatModel = mockChatModel();
		ChatResponse successResponse = new ChatResponse(
				List.of(new Generation(new AssistantMessage("Recovered summary"))));
		when(chatModel.call(any(Prompt.class)))
			.thenThrow(new RuntimeException("rate limited"))
			.thenReturn(successResponse);

		HttpClient httpClient = mockHtmlHttpClient("<html><body><p>Hello world</p></body></html>");
		WebFetchTool tool = new WebFetchTool(ChatClient.builder(chatModel).build(), 100_000, 100, 0, httpClient);
		WebFetchTool.Request request = new WebFetchTool.Request("https://example.com/article", "Summarize");
		ToolContext toolContext = new ToolContext(Collections.emptyMap());

		String first = tool.apply(request, toolContext);
		assertEquals("Error summarizing content: rate limited", first);

		String second = tool.apply(request, toolContext);
		assertEquals("Recovered summary", second);

		String third = tool.apply(request, toolContext);
		assertEquals("Recovered summary", third);

		verify(chatModel, times(2)).call(any(Prompt.class));
		verify(httpClient, times(2)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
	}

	@Test
	@SuppressWarnings("unchecked")
	void testEmptyModelResponseIsNotCachedAndSubsequentCallRecovers() throws Exception {
		ChatModel chatModel = mockChatModel();
		ChatResponse emptyResponse = new ChatResponse(
				List.of(new Generation(new AssistantMessage((String) null))));
		ChatResponse successResponse = new ChatResponse(
				List.of(new Generation(new AssistantMessage("Valid summary"))));
		when(chatModel.call(any(Prompt.class))).thenReturn(emptyResponse, successResponse);

		HttpClient httpClient = mockHtmlHttpClient("<html><body><p>Hello world</p></body></html>");
		WebFetchTool tool = new WebFetchTool(ChatClient.builder(chatModel).build(), 100_000, 100, 0, httpClient);
		WebFetchTool.Request request = new WebFetchTool.Request("https://example.com/empty", "Summarize");
		ToolContext toolContext = new ToolContext(Collections.emptyMap());

		String first = tool.apply(request, toolContext);
		assertEquals("Error: Received empty response from AI model", first);

		String second = tool.apply(request, toolContext);
		assertEquals("Valid summary", second);

		String third = tool.apply(request, toolContext);
		assertEquals("Valid summary", third);

		verify(chatModel, times(2)).call(any(Prompt.class));
		verify(httpClient, times(2)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
	}

	@Test
	@SuppressWarnings("unchecked")
	void testSuccessfulSummaryStartingWithErrorIsStillCached() throws Exception {
		ChatModel chatModel = mockChatModel();
		String legitimateSummary = "Error handling best practices in HTTP APIs";
		ChatResponse successResponse = new ChatResponse(
				List.of(new Generation(new AssistantMessage(legitimateSummary))));
		when(chatModel.call(any(Prompt.class))).thenReturn(successResponse);

		HttpClient httpClient = mockHtmlHttpClient("<html><body><p>Error handling guide</p></body></html>");
		WebFetchTool tool = new WebFetchTool(ChatClient.builder(chatModel).build(), 100_000, 100, 0, httpClient);
		WebFetchTool.Request request = new WebFetchTool.Request("https://example.com/errors", "Summarize");
		ToolContext toolContext = new ToolContext(Collections.emptyMap());

		assertEquals(legitimateSummary, tool.apply(request, toolContext));
		assertEquals(legitimateSummary, tool.apply(request, toolContext));

		verify(chatModel, times(1)).call(any(Prompt.class));
		verify(httpClient, times(1)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
	}

	private static ChatModel mockChatModel() {
		ChatModel chatModel = mock(ChatModel.class);
		when(chatModel.getOptions()).thenReturn(ChatOptions.builder().build());
		return chatModel;
	}

	@SuppressWarnings("unchecked")
	private static HttpClient mockHtmlHttpClient(String html) throws Exception {
		HttpClient httpClient = mock(HttpClient.class);
		HttpResponse<byte[]> httpResponse = mock(HttpResponse.class);
		when(httpResponse.statusCode()).thenReturn(200);
		when(httpResponse.body()).thenReturn(html.getBytes(StandardCharsets.UTF_8));
		when(httpResponse.headers())
			.thenReturn(HttpHeaders.of(Map.of("Content-Type", List.of("text/html; charset=UTF-8")), (a, b) -> true));
		when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(httpResponse);
		return httpClient;
	}

}
