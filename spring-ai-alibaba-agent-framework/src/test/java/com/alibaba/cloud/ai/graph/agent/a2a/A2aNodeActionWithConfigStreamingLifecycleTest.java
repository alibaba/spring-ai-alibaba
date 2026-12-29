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
package com.alibaba.cloud.ai.graph.agent.a2a;

import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.sun.net.httpserver.HttpServer;
import io.a2a.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class A2aNodeActionWithConfigStreamingLifecycleTest {

	private static AgentCardWrapper agentCardForUrl(String url) {
		AgentCard card = mock(AgentCard.class);
		when(card.name()).thenReturn("remote-agent");
		when(card.url()).thenReturn(url);
		return new AgentCardWrapper(card);
	}

	private static String sseChunk(String text) {
		return "data: {\"jsonrpc\":\"2.0\",\"result\":{\"kind\":\"artifact-update\",\"artifact\":{\"parts\":[{\"text\":\""
				+ text + "\"}]}}}\n\n";
	}

	@Test
	@Timeout(10)
	void streamingRespectsDownstreamRequestBackpressureAndDeliversSingleTerminalDone() throws Exception {
		int totalChunks = 10;
		AtomicInteger serverRequestsReceived = new AtomicInteger(0);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
		server.setExecutor(serverExecutor);
		server.createContext("/a2a", exchange -> {
			serverRequestsReceived.incrementAndGet();
			exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				for (int i = 0; i < totalChunks; i++) {
					out.write(sseChunk("c" + i + "-").getBytes(StandardCharsets.UTF_8));
					out.flush();
				}
				out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
				out.flush();
			}
			finally {
				exchange.close();
			}
		});
		server.start();

		// Single-thread I/O scheduler verifies there is no producer/consumer shared-pool deadlock (B1)
		// and demand-driven reading honors request(n) step by step without unbounded buffering (B2).
		Scheduler singleIoScheduler = Schedulers.newSingle("a2a-single-io-test");
		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
			A2aNodeActionWithConfig action = new A2aNodeActionWithConfig(agentCardForUrl(url), "remote-agent", false,
					"messages", "hello", true, false, null, 1, Duration.ofSeconds(5), Duration.ofSeconds(5),
					singleIoScheduler);

			Map<String, Object> result = action.apply(new OverAllState(), RunnableConfig.builder().build());
			@SuppressWarnings("unchecked")
			Flux<GraphResponse<NodeOutput>> flux = (Flux<GraphResponse<NodeOutput>>) result.get("messages");

			List<GraphResponse<NodeOutput>> received = Collections.synchronizedList(new ArrayList<>());
			CountDownLatch firstBatch = new CountDownLatch(1);
			CountDownLatch secondBatch = new CountDownLatch(3);
			CountDownLatch completed = new CountDownLatch(1);
			AtomicReference<Subscription> subRef = new AtomicReference<>();

			flux.subscribe(new BaseSubscriber<>() {
				@Override
				protected void hookOnSubscribe(Subscription subscription) {
					subRef.set(subscription);
					// Initial demand = 0: producer must not emit or open HTTP before demand arrives
				}

				@Override
				protected void hookOnNext(GraphResponse<NodeOutput> value) {
					received.add(value);
					firstBatch.countDown();
					secondBatch.countDown();
				}

				@Override
				protected void hookOnComplete() {
					completed.countDown();
				}
			});

			Thread.sleep(100);
			assertEquals(0, received.size(), "No items should be emitted while demand is 0");
			assertEquals(0, serverRequestsReceived.get(), "HTTP request should wait for positive downstream demand");

			subRef.get().request(1);
			assertTrue(firstBatch.await(2, TimeUnit.SECONDS));
			Thread.sleep(80);
			assertEquals(1, received.size(), "Only 1 item should be emitted after request(1)");

			subRef.get().request(2);
			assertTrue(secondBatch.await(2, TimeUnit.SECONDS));
			Thread.sleep(80);
			assertEquals(3, received.size(), "Exactly 3 items should be emitted after request(1)+request(2)");

			// Drain remaining chunks + terminal done
			subRef.get().request(Long.MAX_VALUE);
			assertTrue(completed.await(5, TimeUnit.SECONDS));

			List<GraphResponse<NodeOutput>> doneSignals = received.stream().filter(GraphResponse::isDone).toList();
			assertEquals(1, doneSignals.size(), "Expected exactly one terminal done signal");

			List<String> chunks = new ArrayList<>();
			for (GraphResponse<NodeOutput> response : received) {
				if (!response.isDone()) {
					chunks.add(((StreamingOutput<?>) response.getOutput().join()).chunk());
				}
			}

			StringBuilder expected = new StringBuilder();
			for (int i = 0; i < totalChunks; i++) {
				expected.append("c").append(i).append("-");
			}
			assertEquals(totalChunks, chunks.size());
			assertEquals(expected.toString(), String.join("", chunks));
			Map<?, ?> donePayload = (Map<?, ?>) doneSignals.get(0).resultValue().orElseThrow();
			assertEquals(expected.toString(), donePayload.get("messages"));
		}
		finally {
			singleIoScheduler.dispose();
			server.stop(0);
			serverExecutor.shutdownNow();
		}
	}

	@Test
	@Timeout(10)
	void streamingCompletesPromptlyAfterDoneMarkerEvenWhenServerKeepsConnectionOpen() throws Exception {
		CountDownLatch releaseServer = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
		server.setExecutor(serverExecutor);
		server.createContext("/a2a", exchange -> {
			exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(sseChunk("hello ").getBytes(StandardCharsets.UTF_8));
				out.write(sseChunk("world").getBytes(StandardCharsets.UTF_8));
				out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
				out.flush();
				// Simulate a keep-alive SSE endpoint that keeps the response body open after [DONE]
				releaseServer.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			finally {
				exchange.close();
			}
		});
		server.start();

		Scheduler ioScheduler = Schedulers.newSingle("a2a-done-keepalive-test");
		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
			A2aNodeActionWithConfig action = new A2aNodeActionWithConfig(agentCardForUrl(url), "remote-agent", false,
					"messages", "hello", true, false, null, 8, Duration.ofSeconds(5), Duration.ofSeconds(10),
					ioScheduler);

			Map<String, Object> result = action.apply(new OverAllState(), RunnableConfig.builder().build());
			@SuppressWarnings("unchecked")
			Flux<GraphResponse<NodeOutput>> flux = (Flux<GraphResponse<NodeOutput>>) result.get("messages");

			long startNanos = System.nanoTime();
			List<GraphResponse<NodeOutput>> responses = flux.collectList().block(Duration.ofSeconds(5));
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

			assertNotNull(responses);
			assertTrue(elapsedMillis < 2_000L,
					"Expected stream to complete immediately after [DONE], took " + elapsedMillis + "ms");
			assertEquals(3, responses.size());
			assertEquals("hello ", ((StreamingOutput<?>) responses.get(0).getOutput().join()).chunk());
			assertEquals("world", ((StreamingOutput<?>) responses.get(1).getOutput().join()).chunk());
			assertTrue(responses.get(2).isDone());
			Map<?, ?> donePayload = (Map<?, ?>) responses.get(2).resultValue().orElseThrow();
			assertEquals("hello world", donePayload.get("messages"));
		}
		finally {
			releaseServer.countDown();
			ioScheduler.dispose();
			server.stop(0);
			serverExecutor.shutdownNow();
		}
	}

	@Test
	@Timeout(10)
	void streamingDefaultSchedulerRunsOnDedicatedIoPoolNotCommonPool() throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
		server.setExecutor(serverExecutor);
		server.createContext("/a2a", exchange -> {
			exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(sseChunk("ok").getBytes(StandardCharsets.UTF_8));
				out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
				out.flush();
			}
			finally {
				exchange.close();
			}
		});
		server.start();

		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
			// Uses default public constructor (DEFAULT_IO_SCHEDULER = "a2a-http-io")
			A2aNodeActionWithConfig action = new A2aNodeActionWithConfig(agentCardForUrl(url), "remote-agent", false,
					"messages", "hello", true);

			Map<String, Object> result = action.apply(new OverAllState(), RunnableConfig.builder().build());
			@SuppressWarnings("unchecked")
			Flux<GraphResponse<NodeOutput>> flux = (Flux<GraphResponse<NodeOutput>>) result.get("messages");

			AtomicBoolean ranOnCommonPool = new AtomicBoolean(true);
			AtomicReference<String> emitThreadName = new AtomicReference<>();
			List<GraphResponse<NodeOutput>> responses = flux.doOnNext(r -> {
				Thread current = Thread.currentThread();
				emitThreadName.compareAndSet(null, current.getName());
				if (!(current instanceof java.util.concurrent.ForkJoinWorkerThread fjw
						&& fjw.getPool() == ForkJoinPool.commonPool())) {
					ranOnCommonPool.set(false);
				}
			}).collectList().block(Duration.ofSeconds(5));

			assertNotNull(responses);
			assertEquals(2, responses.size());
			assertFalse(ranOnCommonPool.get(), "Blocking HTTP I/O must not run on ForkJoinPool.commonPool()");
			assertNotNull(emitThreadName.get());
			assertTrue(emitThreadName.get().startsWith("a2a-http-io"),
					"Expected dedicated a2a-http-io thread, got " + emitThreadName.get());
		}
		finally {
			server.stop(0);
			serverExecutor.shutdownNow();
		}
	}

	@Test
	@Timeout(10)
	void cancellingDownstreamFluxAbortsUpstreamSseConnection() throws Exception {
		CountDownLatch serverDisconnected = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
		server.setExecutor(serverExecutor);
		server.createContext("/a2a", exchange -> {
			exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				for (int i = 0; i < 200; i++) {
					out.write(sseChunk("chunk-" + i).getBytes(StandardCharsets.UTF_8));
					out.flush();
					Thread.sleep(30);
				}
			}
			catch (IOException ex) {
				serverDisconnected.countDown();
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			finally {
				exchange.close();
			}
		});
		server.start();

		Scheduler ioScheduler = Schedulers.newSingle("a2a-io-cancel-test");
		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
			A2aNodeActionWithConfig action = new A2aNodeActionWithConfig(agentCardForUrl(url), "remote-agent", false,
					"messages", "hello", true, false, null, 8, Duration.ofSeconds(5), Duration.ofSeconds(10),
					ioScheduler);

			Map<String, Object> result = action.apply(new OverAllState(), RunnableConfig.builder().build());
			@SuppressWarnings("unchecked")
			Flux<GraphResponse<NodeOutput>> flux = (Flux<GraphResponse<NodeOutput>>) result.get("messages");

			List<GraphResponse<NodeOutput>> firstOnly = flux.take(1).collectList().block(Duration.ofSeconds(5));
			assertNotNull(firstOnly);
			assertEquals(1, firstOnly.size());
			assertTrue(serverDisconnected.await(3, TimeUnit.SECONDS),
					"Cancelling downstream Flux must abort the upstream SSE HTTP connection");
		}
		finally {
			ioScheduler.dispose();
			server.stop(0);
			serverExecutor.shutdownNow();
		}
	}

	@Test
	@Timeout(10)
	void streamingRespectsConfiguredResponseTimeout() throws Exception {
		CountDownLatch releaseServer = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
		server.setExecutor(serverExecutor);
		server.createContext("/a2a", exchange -> {
			try {
				releaseServer.await(5, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			finally {
				exchange.close();
			}
		});
		server.start();

		Scheduler ioScheduler = Schedulers.newSingle("a2a-io-timeout-test");
		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
			A2aNodeActionWithConfig action = new A2aNodeActionWithConfig(agentCardForUrl(url), "remote-agent", false,
					"messages", "hello", true, false, null, 8, Duration.ofMillis(300), Duration.ofMillis(300),
					ioScheduler);

			Map<String, Object> result = action.apply(new OverAllState(), RunnableConfig.builder().build());
			@SuppressWarnings("unchecked")
			Flux<GraphResponse<NodeOutput>> flux = (Flux<GraphResponse<NodeOutput>>) result.get("messages");

			long startNanos = System.nanoTime();
			List<GraphResponse<NodeOutput>> responses = flux.collectList().block(Duration.ofSeconds(5));
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

			assertNotNull(responses);
			assertTrue(elapsedMillis < 3_000L, "Expected response timeout to trigger promptly, took " + elapsedMillis);
			assertEquals(2, responses.size());
			StreamingOutput<?> errorOutput = (StreamingOutput<?>) responses.get(0).getOutput().join();
			assertTrue(errorOutput.chunk().toLowerCase().contains("timed out")
					|| errorOutput.chunk().toLowerCase().contains("timeout"),
					"Expected timeout error message, got: " + errorOutput.chunk());
			assertTrue(responses.get(1).isDone());
		}
		finally {
			releaseServer.countDown();
			ioScheduler.dispose();
			server.stop(0);
			serverExecutor.shutdownNow();
		}
	}

	@Test
	@Timeout(10)
	void nonStreamingCallRespectsConfiguredResponseTimeout() throws Exception {
		CountDownLatch releaseServer = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
		server.setExecutor(serverExecutor);
		server.createContext("/a2a", exchange -> {
			try {
				releaseServer.await(5, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			finally {
				exchange.close();
			}
		});
		server.start();

		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
			A2aNodeActionWithConfig action = new A2aNodeActionWithConfig(agentCardForUrl(url), "remote-agent", false,
					"messages", "hello", false, false, null, 8, Duration.ofMillis(300), Duration.ofMillis(300), null);

			Exception thrown = assertThrows(Exception.class,
					() -> action.apply(new OverAllState(), RunnableConfig.builder().build()));
			assertInstanceOf(SocketTimeoutException.class, thrown);
		}
		finally {
			releaseServer.countDown();
			server.stop(0);
			serverExecutor.shutdownNow();
		}
	}

}
