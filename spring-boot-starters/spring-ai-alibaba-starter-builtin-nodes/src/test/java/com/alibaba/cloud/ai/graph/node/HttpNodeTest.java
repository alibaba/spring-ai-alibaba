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
package com.alibaba.cloud.ai.graph.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.node.HttpNode.AuthConfig;
import com.alibaba.cloud.ai.graph.node.HttpNode.BodyData;
import com.alibaba.cloud.ai.graph.node.HttpNode.BodyType;
import com.alibaba.cloud.ai.graph.node.HttpNode.HttpRequestNodeBody;
import com.alibaba.cloud.ai.graph.node.HttpNode.RetryConfig;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.utils.InMemoryFileStorage;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import okhttp3.HttpUrl;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class HttpNodeTest {

	private MockWebServer mockWebServer;

	private WebClient webClient;

	private String baseUrl;

	@BeforeEach
	void setUp() throws IOException {
		mockWebServer = new MockWebServer();
		mockWebServer.start();
		baseUrl = mockWebServer.url("/").toString();
		webClient = WebClient.create(baseUrl);
	}

	@AfterEach
	void tearDown() throws IOException {
		mockWebServer.shutdown();
	}

	@Test
	void testHttpGetSuccess() throws Exception {
		mockWebServer.enqueue(new MockResponse().setBody("{\"message\":\"success\"}")
			.setHeader(HttpHeaders.CONTENT_TYPE, "application/json"));

		String url = mockWebServer.url("/test").toString();
		HttpNode node = HttpNode.builder()
			.webClient(webClient)
			.method(HttpMethod.GET)
			.url(url)
			.body(new HttpRequestNodeBody())
			.build();

		OverAllState state = new OverAllState();
		Map<String, Object> result = node.apply(state);

		Map<String, Object> messages = (Map<String, Object>) result.get("messages");
		assertEquals(HttpStatus.OK.value(), messages.get("status"));
		Map<String, Object> body = (Map<String, Object>) messages.get("body");
		assertEquals("success", body.get("message"));

		RecordedRequest request = mockWebServer.takeRequest();
		assertEquals("GET", request.getMethod());
		assertEquals("/test", request.getPath());
	}

	@Test
	void testVariableReplacement() throws Exception {
		mockWebServer.enqueue(new MockResponse().setBody("OK"));

		String url = baseUrl + "${pathVar}";
		HttpNode node = HttpNode.builder()
			.webClient(webClient)
			.method(HttpMethod.GET)
			.url(url)
			.header("X-Header", "${headerVal}")
			.queryParam("param", "${queryVal}")
			.build();

		OverAllState state = new OverAllState(
				Map.of("pathVar", "users", "headerVal", "test-header", "queryVal", "test-query"));

		node.apply(state);

		RecordedRequest request = mockWebServer.takeRequest();
		HttpUrl httpUrl = request.getRequestUrl();
		assertEquals("/users", httpUrl.encodedPath());
		assertEquals("test-query", httpUrl.queryParameter("param"));
		assertEquals("test-header", request.getHeader("X-Header"));
	}

	@Test
	void testRawTextBodyVariableReplacement() throws Exception {
		mockWebServer.enqueue(new MockResponse().setBody("OK"));

		String url = mockWebServer.url("/echo").toString();
		HttpNode node = HttpNode.builder()
			.webClient(webClient)
			.method(HttpMethod.POST)
			.url(url)
			.body(HttpRequestNodeBody.from("Hello ${name}"))
			.build();

		OverAllState state = new OverAllState(Map.of("name", "Alice"));
		node.apply(state);

		RecordedRequest request = mockWebServer.takeRequest();
		assertEquals("Hello Alice", request.getBody().readUtf8());
		assertEquals("text/plain", request.getHeader("Content-Type"));
	}

	@Test
	void testFormUrlencodedBodyVariableReplacement() throws Exception {
		mockWebServer.enqueue(new MockResponse().setBody("OK"));

		HttpRequestNodeBody formBody = new HttpRequestNodeBody();
		formBody.setType(BodyType.X_WWW_FORM_URLENCODED);

		BodyData d1 = new BodyData();
		d1.setType(BodyType.X_WWW_FORM_URLENCODED);
		d1.setKey("field1");
		d1.setValue("${val1}");
		BodyData d2 = new BodyData();
		d2.setType(BodyType.X_WWW_FORM_URLENCODED);
		d2.setKey("field2");
		d2.setValue("${val2}");
		formBody.setData(List.of(d1, d2));

		String url = mockWebServer.url("/form").toString();
		HttpNode node = HttpNode.builder().webClient(webClient).method(HttpMethod.POST).url(url).body(formBody).build();

		OverAllState state = new OverAllState(Map.of("val1", "v1", "val2", "v2"));
		node.apply(state);

		RecordedRequest request = mockWebServer.takeRequest();

		assertEquals("field1=v1&field2=v2", request.getBody().readUtf8());
		assertEquals("application/x-www-form-urlencoded", request.getHeader("Content-Type"));
	}

	@Test
	void testPlainTextResponse() throws Exception {
		mockWebServer
			.enqueue(new MockResponse().setBody("plain response").setHeader(HttpHeaders.CONTENT_TYPE, "text/plain"));

		String url = mockWebServer.url("/plain").toString();
		HttpNode node = HttpNode.builder().webClient(webClient).method(HttpMethod.GET).url(url).build();

		Map<String, Object> result = node.apply(new OverAllState());
		Map<String, Object> messages = (Map<String, Object>) result.get("messages");

		assertEquals(HttpStatus.OK.value(), messages.get("status"));
		assertEquals("plain response", messages.get("body"));
	}

	@Test
	void testNon2xxResponse() throws Exception {
		mockWebServer.enqueue(new MockResponse().setResponseCode(404)
			.setBody("{\"error\":\"Not Found\"}")
			.setHeader(HttpHeaders.CONTENT_TYPE, "application/json"));

		String url = mockWebServer.url("/notfound").toString();
		HttpNode node = HttpNode.builder()
			.webClient(webClient)
			.method(HttpMethod.GET)
			.url(url)
			.retryConfig(new RetryConfig(0, 0, false))
			.build();

		Map<String, Object> result = node.apply(new OverAllState());
		Map<String, Object> messages = (Map<String, Object>) result.get("messages");

		assertEquals(404, messages.get("status"));
		Map<String, Object> body = (Map<String, Object>) messages.get("body");
		assertEquals("Not Found", body.get("error"));
	}

	@Test
	void testApply_WithFileResponse() throws Exception {
		InputStream is = getClass().getResourceAsStream("/test.png");
		assertNotNull(is, "测试资源 test.png 未找到，请将文件放在 src/test/resources/ 根目录下");
		byte[] fileBytes = is.readAllBytes();
		MockResponse mockResponse = new MockResponse().setResponseCode(200)
			.addHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"test.png\"")
			.addHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE)
			.setBody(new okio.Buffer().write(fileBytes));
		mockWebServer.enqueue(mockResponse);

		String url = mockWebServer.url("/test.png").toString();
		HttpNode node = HttpNode.builder().webClient(webClient).url(url).build();

		Map<String, Object> result = node.apply(new OverAllState());
		Map<String, Object> messages = (Map<String, Object>) result.get("messages");

		assertTrue(messages.containsKey("files"), "应包含 files 键");
		@SuppressWarnings("unchecked")
		List<String> files = (List<String>) messages.get("files");
		String fileId = files.get(0);
		assertNotNull(fileId, "应有 File ID");

		InMemoryFileStorage.FileRecord record = InMemoryFileStorage.get(fileId);
		assertNotNull(record, "应能通过 ID 获取缓存的 FileRecord");
		assertEquals("test.png", record.getName(), "record 名称应为 test.png");
		assertArrayEquals(fileBytes, record.getContent(), "缓存的内容应与原始字节一致");
		InMemoryFileStorage.clear();
	}

	@Test
	@SuppressWarnings("unchecked")
	void binaryApplicationResponseWithoutContentDispositionIsStoredAsFile() throws Exception {
		InputStream is = getClass().getResourceAsStream("/test.png");
		assertNotNull(is);
		byte[] fileBytes = is.readAllBytes();
		mockWebServer.enqueue(new MockResponse().setResponseCode(200)
			.addHeader(HttpHeaders.CONTENT_TYPE, "application/pdf")
			.setBody(new okio.Buffer().write(fileBytes)));

		HttpNode node = HttpNode.builder().webClient(webClient).url(mockWebServer.url("/report").toString()).build();

		Map<String, Object> messages = (Map<String, Object>) node.apply(new OverAllState()).get("messages");

		assertTrue(messages.containsKey("files"), "binary application/* body should be stored as a file");
		List<String> files = (List<String>) messages.get("files");
		assertArrayEquals(fileBytes, InMemoryFileStorage.get(files.get(0)).getContent());

		HttpNode.releaseFiles(messages);
		assertNull(InMemoryFileStorage.get(files.get(0)), "a released file should no longer be stored");
	}

	@Test
	void repeatedDownloadsLeaveNothingStoredOnceTheirResponsesAreReleased() throws Exception {
		byte[] fileBytes = testPng();
		int downloads = 5;
		List<Map<String, Object>> responses = new ArrayList<>();
		List<String> fileIds = new ArrayList<>();
		for (int i = 0; i < downloads; i++) {
			Map<String, Object> response = download(fileBytes);
			responses.add(response);
			fileIds.addAll(fileIdsOf(response));
		}
		assertEquals(downloads, fileIds.stream().distinct().count(), "every download should get its own file id");
		for (String fileId : fileIds) {
			assertArrayEquals(fileBytes, InMemoryFileStorage.get(fileId).getContent());
		}

		responses.forEach(HttpNode::releaseFiles);

		for (String fileId : fileIds) {
			assertNull(InMemoryFileStorage.get(fileId), "a released file should no longer be stored");
		}
	}

	@Test
	void releasingOneResponseKeepsTheFilesOfOtherResponses() throws Exception {
		byte[] fileBytes = testPng();
		Map<String, Object> first = download(fileBytes);
		Map<String, Object> second = download(fileBytes);
		String firstId = fileIdsOf(first).get(0);
		String secondId = fileIdsOf(second).get(0);

		HttpNode.releaseFiles(first);

		assertNull(InMemoryFileStorage.get(firstId), "the released response's file should be gone");
		assertArrayEquals(fileBytes, InMemoryFileStorage.get(secondId).getContent(),
				"the other response's file should still be available");

		// Releasing the same response again changes nothing for the other response.
		HttpNode.releaseFiles(first);
		assertNotNull(InMemoryFileStorage.get(secondId));

		HttpNode.releaseFiles(second);
		assertNull(InMemoryFileStorage.get(secondId));
	}

	@Test
	@SuppressWarnings("unchecked")
	void releasingAResponseWithoutFilesDoesNothing() throws Exception {
		mockWebServer
			.enqueue(new MockResponse().setBody("plain response").setHeader(HttpHeaders.CONTENT_TYPE, "text/plain"));
		HttpNode node = HttpNode.builder().webClient(webClient).url(mockWebServer.url("/plain").toString()).build();
		Map<String, Object> messages = (Map<String, Object>) node.apply(new OverAllState()).get("messages");

		assertDoesNotThrow(() -> HttpNode.releaseFiles(messages));
		assertDoesNotThrow(() -> HttpNode.releaseFiles(null));
		assertEquals("plain response", messages.get("body"));
	}

	private byte[] testPng() throws IOException {
		try (InputStream is = getClass().getResourceAsStream("/test.png")) {
			assertNotNull(is);
			return is.readAllBytes();
		}
	}

	/**
	 * Downloads a binary body whose content type does not mark it as a file, and returns
	 * the response map the node produced.
	 */
	@SuppressWarnings("unchecked")
	private Map<String, Object> download(byte[] fileBytes) throws Exception {
		mockWebServer.enqueue(new MockResponse().setResponseCode(200)
			.addHeader(HttpHeaders.CONTENT_TYPE, "application/pdf")
			.setBody(new okio.Buffer().write(fileBytes)));
		HttpNode node = HttpNode.builder().webClient(webClient).url(mockWebServer.url("/report").toString()).build();
		return (Map<String, Object>) node.apply(new OverAllState()).get("messages");
	}

	@SuppressWarnings("unchecked")
	private static List<String> fileIdsOf(Map<String, Object> response) {
		assertTrue(response.containsKey("files"), "binary application/* body should be stored as a file");
		return (List<String>) response.get("files");
	}

	@Test
	@SuppressWarnings("unchecked")
	void applicationResponseInItsDeclaredCharsetStaysText() throws Exception {
		String sql = "select 'é' from dual";
		mockWebServer.enqueue(new MockResponse().setResponseCode(200)
			.addHeader(HttpHeaders.CONTENT_TYPE, "application/sql; charset=UTF-16")
			.setBody(new okio.Buffer().write(sql.getBytes(StandardCharsets.UTF_16))));

		HttpNode node = HttpNode.builder().webClient(webClient).url(mockWebServer.url("/query").toString()).build();

		Map<String, Object> messages = (Map<String, Object>) node.apply(new OverAllState()).get("messages");

		assertEquals(sql, messages.get("body"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void utf8ApplicationResponseWithoutContentDispositionStaysText() throws Exception {
		mockWebServer.enqueue(new MockResponse().setResponseCode(200)
			.addHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE)
			.setBody("plain text body"));

		HttpNode node = HttpNode.builder().webClient(webClient).url(mockWebServer.url("/text").toString()).build();

		Map<String, Object> messages = (Map<String, Object>) node.apply(new OverAllState()).get("messages");

		assertEquals("plain text body", messages.get("body"));
	}

	@Test
	@Timeout(60)
	void utf8JsonWithAWrongDeclaredCharsetIsParsedAsUtf8() throws Exception {
		byte[] json = "{\"a\":\"café\"}".getBytes(StandardCharsets.UTF_8);

		assertEquals(Map.of("a", "café"), fetch("application/json; charset=ISO-8859-1", json).get("body"));
		assertEquals(Map.of("a", "café"), fetch("application/json; charset=US-ASCII", json).get("body"));
		assertEquals(Map.of("a", "café"), fetch("application/json", json).get("body"));
	}

	@Test
	@Timeout(60)
	void utf8TextWithAWrongDeclaredCharsetIsReadAsUtf8() throws Exception {
		String text = "café,1\nnaïve,2\n";
		byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);

		assertEquals(text, fetch("text/plain; charset=US-ASCII", utf8).get("body"));
		assertEquals(text, fetch("text/plain; charset=ISO-8859-1", utf8).get("body"));
		assertEquals(text, fetch("application/octet-stream; charset=ISO-8859-1", utf8).get("body"));
		assertEquals(text, fetch("application/octet-stream; charset=US-ASCII", utf8).get("body"));
		if (Charset.isSupported("GBK")) {
			assertEquals(text, fetch("text/csv; charset=GBK", utf8).get("body"));
		}
	}

	@Test
	@Timeout(60)
	void utf8BodyDeclaredAsUtf16IsReadAsUtf8() throws Exception {
		byte[] json = "{\"a\":\"café\"}".getBytes(StandardCharsets.UTF_8);
		assertEquals(Map.of("a", "café"), fetch("application/json; charset=UTF-16", json).get("body"));

		// An even number of bytes, so the body is also well-formed UTF-16.
		String even = "plain text body!";
		assertEquals(even,
				fetch("application/octet-stream; charset=UTF-16", even.getBytes(StandardCharsets.UTF_8)).get("body"));
		assertEquals(even, fetch("text/plain; charset=UTF-16LE", even.getBytes(StandardCharsets.UTF_8)).get("body"));

		// An odd number of bytes (11 and 3), so the body is not well-formed UTF-16.
		String odd = "naïve text";
		assertEquals(odd,
				fetch("application/octet-stream; charset=UTF-16", odd.getBytes(StandardCharsets.UTF_8)).get("body"));
		assertEquals("a\0b", fetch("application/octet-stream; charset=UTF-16", new byte[] { 'a', 0, 'b' }).get("body"));

		String withUtf8Bom = "\uFEFFselect 1";
		assertEquals(withUtf8Bom,
				fetch("application/sql; charset=UTF-16", withUtf8Bom.getBytes(StandardCharsets.UTF_8)).get("body"));
	}

	@Test
	@Timeout(60)
	void utf16TextStaysTextWithAndWithoutAByteOrderMark() throws Exception {
		// Without non-ASCII characters every byte of the UTF-16 form is also valid UTF-8.
		String sql = "select 1 from dual";
		byte[] bigEndian = sql.getBytes(StandardCharsets.UTF_16BE);
		byte[] littleEndian = sql.getBytes(StandardCharsets.UTF_16LE);

		assertEquals(sql, fetch("application/sql; charset=UTF-16", sql.getBytes(StandardCharsets.UTF_16)).get("body"));
		assertEquals(sql,
				fetch("application/sql; charset=UTF-16", concat(new byte[] { (byte) 0xFF, (byte) 0xFE }, littleEndian))
					.get("body"));
		assertEquals(sql, fetch("application/sql; charset=UTF-16", bigEndian).get("body"));
		assertEquals(sql, fetch("application/sql; charset=UTF-16BE", bigEndian).get("body"));
		assertEquals(sql, fetch("application/sql; charset=UTF-16LE", littleEndian).get("body"));
		assertEquals(sql, fetch("text/plain; charset=UTF-16LE", littleEndian).get("body"));
		assertEquals(sql, fetch("application/sql; charset=UTF-32BE", sql.getBytes("UTF-32BE")).get("body"));

		assertEquals(Map.of("a", 1),
				fetch("application/json; charset=UTF-16BE", "{\"a\":1}".getBytes(StandardCharsets.UTF_16BE))
					.get("body"));
		assertEquals(Map.of("a", "café"),
				fetch("application/json; charset=UTF-16", "{\"a\":\"café\"}".getBytes(StandardCharsets.UTF_16))
					.get("body"));
	}

	@Test
	@Timeout(60)
	void legacyTextInItsDeclaredCharsetStaysTextInThatCharset() throws Exception {
		String latin = "café,1\nnaïve,2\n";
		byte[] latinBytes = latin.getBytes(StandardCharsets.ISO_8859_1);
		assertEquals(latin, fetch("text/plain; charset=ISO-8859-1", latinBytes).get("body"));
		assertEquals(latin, fetch("application/octet-stream; charset=ISO-8859-1", latinBytes).get("body"));

		assumeTrue(Charset.isSupported("GBK"));
		String chinese = "中文,1\n";
		byte[] gbkBytes = chinese.getBytes("GBK");
		assertEquals(chinese, fetch("text/plain; charset=GBK", gbkBytes).get("body"));
		assertEquals(chinese, fetch("application/csv; charset=GBK", gbkBytes).get("body"));
	}

	@Test
	@Timeout(60)
	void textWithoutADeclaredCharsetIsDecodedAsUtf8() throws Exception {
		String text = "café,1\nnaïve,2\n";
		assertEquals(text, fetch("text/plain", text.getBytes(StandardCharsets.UTF_8)).get("body"));
		assertEquals(text, fetch("application/octet-stream", text.getBytes(StandardCharsets.UTF_8)).get("body"));

		// Text that is not valid UTF-8 keeps its ASCII characters and gets replacement
		// characters for the rest.
		assertEquals(text.replace('\u00E9', '\uFFFD').replace('\u00EF', '\uFFFD'),
				fetch("text/plain", text.getBytes(StandardCharsets.ISO_8859_1)).get("body"));
	}

	@Test
	@Timeout(60)
	@SuppressWarnings("unchecked")
	void binaryBodyWithADeclaredCharsetIsStoredAsFile() throws Exception {
		byte[] fileBytes = testPng();

		Map<String, Object> messages = fetch("application/octet-stream; charset=UTF-16", fileBytes);

		assertFalse(messages.containsKey("body"), "a body that is not text in any charset should not be decoded");
		List<String> files = (List<String>) messages.get("files");
		assertNotNull(files, "a body that is not text in any charset should be stored as a file");
		assertArrayEquals(fileBytes, InMemoryFileStorage.get(files.get(0)).getContent());
		HttpNode.releaseFiles(messages);
	}

	@Test
	@Timeout(60)
	void emptyBodyWithADeclaredCharsetHasNeitherBodyNorFiles() throws Exception {
		Map<String, Object> messages = fetch("application/octet-stream; charset=UTF-16", new byte[0]);

		assertEquals(HttpStatus.OK.value(), messages.get("status"));
		assertFalse(messages.containsKey("body"));
		assertFalse(messages.containsKey("files"));
	}

	@Test
	@Timeout(60)
	void unsupportedDeclaredCharsetFailsTheRequest() {
		answerEveryRequestWith("text/plain; charset=foo", "plain response".getBytes(StandardCharsets.UTF_8));
		HttpNode node = HttpNode.builder()
			.webClient(webClient)
			.url(mockWebServer.url("/charset").toString())
			.retryConfig(new RetryConfig(0, 0, false))
			.build();

		assertThrows(InvalidMediaTypeException.class, () -> node.apply(new OverAllState()));
		assertEquals(1, mockWebServer.getRequestCount());
	}

	/**
	 * Sends one GET through a node with the default configuration, and returns the
	 * response map the node produced for the given content type and body.
	 */
	@SuppressWarnings("unchecked")
	private Map<String, Object> fetch(String contentType, byte[] body) throws Exception {
		answerEveryRequestWith(contentType, body);
		HttpNode node = HttpNode.builder().webClient(webClient).url(mockWebServer.url("/charset").toString()).build();
		return (Map<String, Object>) node.apply(new OverAllState()).get("messages");
	}

	/**
	 * Answers every request with the same response. The node retries a failed attempt
	 * by default, and a queue with one response would leave the retry waiting for ever.
	 */
	private void answerEveryRequestWith(String contentType, byte[] body) {
		mockWebServer.setDispatcher(new Dispatcher() {
			@Override
			public MockResponse dispatch(RecordedRequest request) {
				return new MockResponse().setResponseCode(200)
					.addHeader(HttpHeaders.CONTENT_TYPE, contentType)
					.setBody(new okio.Buffer().write(body));
			}
		});
	}

	private static byte[] concat(byte[] first, byte[] second) {
		byte[] all = new byte[first.length + second.length];
		System.arraycopy(first, 0, all, 0, first.length);
		System.arraycopy(second, 0, all, first.length, second.length);
		return all;
	}

	@Test
	void testBasicAuth() throws Exception {
		mockWebServer.enqueue(new MockResponse().setBody("OK"));

		String url = mockWebServer.url("/secure").toString();
		AuthConfig authConfig = AuthConfig.basic("user", "pass");

		HttpNode node = HttpNode.builder()
			.webClient(webClient)
			.method(HttpMethod.GET)
			.url(url)
			.auth(authConfig)
			.build();

		node.apply(new OverAllState());

		RecordedRequest request = mockWebServer.takeRequest();
		String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
		assertNotNull(authHeader);
		assertTrue(authHeader.startsWith("Basic "));
	}

	@Test
	void testRetryOnNetworkFailure() {
		mockWebServer.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
		mockWebServer.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
		mockWebServer.enqueue(new MockResponse().setBody("OK").setHeader(HttpHeaders.CONTENT_TYPE, "text/plain"));

		String url = mockWebServer.url("/retry-fail").toString();
		HttpNode node = HttpNode.builder()
			.webClient(webClient)
			.method(HttpMethod.GET)
			.url(url)
			.retryConfig(new RetryConfig(3, 1000, true))
			.build();

		Map<String, Object> result = assertDoesNotThrow(() -> node.apply(new OverAllState()));
		Map<String, Object> messages = (Map<String, Object>) result.get("messages");
		assertEquals(HttpStatus.OK.value(), messages.get("status"));

		assertEquals(3, mockWebServer.getRequestCount());
	}

	@Test
	void testShouldNotRetryWhenRetryDisabled() {
		mockWebServer.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
		mockWebServer.enqueue(new MockResponse().setBody("OK").setHeader(HttpHeaders.CONTENT_TYPE, "text/plain"));

		String url = mockWebServer.url("/retry-disabled").toString();
		HttpNode node = HttpNode.builder()
				.webClient(webClient)
				.method(HttpMethod.POST)
				.url(url)
				.retryConfig(new RetryConfig(3, 100, false))
				.build();

		assertThrows(Exception.class, () -> node.apply(new OverAllState()));

		assertEquals(1, mockWebServer.getRequestCount());
	}

	@Test
	void testJsonBodyAndVariableReplace() throws Exception {
		mockWebServer.enqueue(new MockResponse().setResponseCode(200)
			.setBody("OK")
			.setHeader(HttpHeaders.CONTENT_TYPE, "text/plain"));
		OverAllState state = new OverAllState();
		state.registerKeyAndStrategy("key1", new ReplaceStrategy());
		state.registerKeyAndStrategy("key2", new ReplaceStrategy());
		state.registerKeyAndStrategy("key3", new ReplaceStrategy());
		String nestedJson = """
				{
				  "user": {
				    "id": 123,
				    "name": "Alice",
				    "contact": {
				      "email": "alice@example.com",
				      "phones": [
				        {"type": "mobile", "number": "123-4567"},
				        {"type": "work", "number": "987-6543"}
				      ]
				    }
				  },
				  "order": {
				    "orderId": "ORD-001",
				    "items": [
				      {"sku": "A123", "qty": 2, "price": 50.0},
				      {"sku": "B456", "qty": 1, "price": 25.5}
				    ]
				  }
				}""";

		state.updateState(Map.of("key1", "value1", "key2",
				"```json\n{\"person\":{\"name\":\"Tom\",\"age\":28,\"address\":{\"city\":\"Beijing\",\"zipcode\":\"100000\"}}}\n```",
				"key3", nestedJson));

		String myJson = "{" + "\"type\": \"JSON\", " + "\"data\": {" + "\"key1out\": \"${key1}\", "
				+ "\"key2out\": \"${key2}\", " + "\"key3out\": \"${key3}\"" + "}" + "}";

		HttpNode node = HttpNode.builder()
			.url(mockWebServer.url("/mock").toString())
			.method(HttpMethod.POST)
			.header("Content-Type", "application/json")
			.body(HttpRequestNodeBody.fromJson(myJson))
			.retryConfig(new RetryConfig(3, 100, true))
			.outputKey("http_node_output")
			.build();

		Map<String, Object> result = assertDoesNotThrow(() -> node.apply(state));
		Map<String, Object> messages = (Map<String, Object>) result.get("messages");
		assertEquals(HttpStatus.OK.value(), messages.get("status"));

		RecordedRequest request = mockWebServer.takeRequest();
		assertEquals("/mock", request.getPath());
		assertEquals("POST", request.getMethod());
		assertEquals("application/json", request.getHeader("Content-Type"));

		String expectedBody = "{" + "\"key1out\": \"value1\", "
				+ "\"key2out\": {\"person\":{\"name\":\"Tom\",\"age\":28,\"address\":{\"city\":\"Beijing\",\"zipcode\":\"100000\"}}}, "
				+ "\"key3out\": " + nestedJson + "}";
		assertEquals(expectedBody.replaceAll("\\s+", ""), request.getBody().readUtf8().replaceAll("\\s+", ""));

	}

}
