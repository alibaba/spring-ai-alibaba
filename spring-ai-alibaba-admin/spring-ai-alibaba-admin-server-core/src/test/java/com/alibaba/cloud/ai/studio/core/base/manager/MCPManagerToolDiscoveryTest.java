/*
 * Copyright 2025 the original author or authors.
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

package com.alibaba.cloud.ai.studio.core.base.manager;

import com.alibaba.cloud.ai.studio.core.base.entity.McpServerEntity;
import com.alibaba.cloud.ai.studio.runtime.domain.mcp.McpTool;
import com.alibaba.cloud.ai.studio.runtime.enums.McpServerStatusEnum;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MCPManagerToolDiscoveryTest {

	private static McpServerEntity sseServer(String code) {
		return sseServer(code, "http://localhost:8080");
	}

	private static McpServerEntity sseServer(String code, String host) {
		McpServerEntity entity = new McpServerEntity();
		entity.setServerCode(code);
		entity.setStatus(McpServerStatusEnum.Normal.getCode());
		entity.setInstallType("SSE");
		entity.setHost(host);
		entity.setDeployConfig("{}");
		return entity;
	}

	@Test
	void getToolsCancelsTaskAndClosesClientExactlyOnceOnTimeout() throws Exception {
		RedisManager redisManager = mock(RedisManager.class);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		CountDownLatch initEntered = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		AtomicReference<Duration> observedTimeout = new AtomicReference<>();

		McpSyncClient hangingClient = mock(McpSyncClient.class);
		doAnswer(inv -> {
			initEntered.countDown();
			try {
				Thread.sleep(5_000);
			}
			catch (InterruptedException e) {
				interrupted.countDown();
				Thread.currentThread().interrupt();
				throw new RuntimeException(e);
			}
			return null;
		}).when(hangingClient).initialize();

		MCPManager manager = new MCPManager(redisManager, executor, Duration.ofMillis(150)) {
			@Override
			public McpSyncClient getMcpSyncClient(McpServerEntity entity, Duration timeout) {
				observedTimeout.set(timeout);
				return hangingClient;
			}
		};

		try {
			List<McpTool> result = manager.getTools(sseServer("srv-slow"));
			assertThat(result).isEmpty();
			assertThat(observedTimeout.get()).isEqualTo(Duration.ofMillis(150));
			assertThat(initEntered.await(2, TimeUnit.SECONDS)).isTrue();
			assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
			// Wait for the single worker thread to complete its finally block before asserting close count
			executor.submit(() -> {
			}).get(2, TimeUnit.SECONDS);
			verify(hangingClient, times(1)).close();
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void getToolsReturnsEmptyListWhenExecutorRejectsSubmission() {
		RedisManager redisManager = mock(RedisManager.class);
		ExecutorService saturatedExecutor = mock(ExecutorService.class);
		when(saturatedExecutor.submit(any(Callable.class)))
			.thenThrow(new RejectedExecutionException("executor saturated"));

		MCPManager manager = new MCPManager(redisManager, saturatedExecutor, Duration.ofSeconds(3));
		List<McpTool> result = manager.getTools(sseServer("srv-rejected"));
		assertThat(result).isEmpty();
	}

	@Test
	void getToolsDirectRunsOnCallerThreadWithoutNestedExecutorSubmission() {
		RedisManager redisManager = mock(RedisManager.class);
		ExecutorService forbiddenExecutor = mock(ExecutorService.class);
		when(forbiddenExecutor.submit(any(Callable.class)))
			.thenThrow(new AssertionError("getToolsDirect must not submit nested tasks"));

		McpSyncClient client = mock(McpSyncClient.class);
		McpSchema.JsonSchema schema = new McpSchema.JsonSchema("object", Map.of(), List.of(), false);
		McpSchema.Tool tool = new McpSchema.Tool("search", "Search docs", schema);
		when(client.listTools()).thenReturn(new McpSchema.ListToolsResult(List.of(tool), null));

		AtomicBoolean ranOnCaller = new AtomicBoolean(false);
		Thread callerThread = Thread.currentThread();

		MCPManager manager = new MCPManager(redisManager, forbiddenExecutor, Duration.ofSeconds(3)) {
			@Override
			public McpSyncClient getMcpSyncClient(McpServerEntity entity, Duration timeout) {
				ranOnCaller.set(Thread.currentThread() == callerThread);
				return client;
			}
		};

		AtomicReference<McpSyncClient> holder = new AtomicReference<>();
		List<McpTool> tools = manager.getToolsDirect(sseServer("srv-fast"), Duration.ofSeconds(3), holder);

		assertThat(ranOnCaller.get()).isTrue();
		assertThat(tools).hasSize(1);
		assertThat(tools.get(0).getName()).isEqualTo("search");
		assertThat(holder.get()).isNull();
		verify(client, times(1)).close();
	}

	@Test
	void getToolsAbortsHangingRealSseEndpointWithinDiscoveryTimeout() throws Exception {
		CountDownLatch sseConnected = new CountDownLatch(1);
		CountDownLatch releaseServer = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ExecutorService serverPool = Executors.newSingleThreadExecutor();
		server.setExecutor(serverPool);
		server.createContext("/sse", exchange -> {
			exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
			exchange.sendResponseHeaders(200, 0);
			exchange.getResponseBody().flush();
			sseConnected.countDown();
			try {
				releaseServer.await(5, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			finally {
				exchange.close();
			}
		});
		server.start();

		ExecutorService discoveryExecutor = Executors.newSingleThreadExecutor();
		RedisManager redisManager = mock(RedisManager.class);
		MCPManager manager = new MCPManager(redisManager, discoveryExecutor, Duration.ofMillis(300));
		String host = "http://127.0.0.1:" + server.getAddress().getPort();

		try {
			long startNanos = System.nanoTime();
			List<McpTool> tools = manager.getTools(sseServer("srv-hanging-sse", host));
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

			assertThat(tools).isEmpty();
			assertThat(sseConnected.await(2, TimeUnit.SECONDS)).isTrue();
			assertThat(elapsedMillis).isLessThan(2_000L);
			// Worker thread must finish promptly rather than remaining blocked for 60s
			discoveryExecutor.submit(() -> {
			}).get(2, TimeUnit.SECONDS);
		}
		finally {
			releaseServer.countDown();
			server.stop(0);
			serverPool.shutdownNow();
			discoveryExecutor.shutdownNow();
		}
	}

}
