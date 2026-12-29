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

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.NodeActionWithConfig;
import com.alibaba.cloud.ai.graph.async.AsyncGenerator;
import com.alibaba.cloud.ai.graph.async.AsyncGeneratorQueue;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;

import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.util.StringUtils;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import static java.lang.String.format;

public class A2aNodeActionWithConfig implements NodeActionWithConfig {

	private static final int DEFAULT_STREAMING_QUEUE_CAPACITY = 1000;

	private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(30);

	private static final Duration DEFAULT_RESPONSE_TIMEOUT = Duration.ofMinutes(5);

	private static final long ENQUEUE_POLL_MILLIS = 50L;

	private static final Scheduler DEFAULT_IO_SCHEDULER = Schedulers.newBoundedElastic(
			Schedulers.DEFAULT_BOUNDED_ELASTIC_SIZE, Schedulers.DEFAULT_BOUNDED_ELASTIC_QUEUESIZE, "a2a-http-io", 60,
			true);

	private final String agentName;

	private final AgentCardWrapper agentCard;

	private final boolean includeContents;

	private final String outputKeyToParent;

	private final boolean streaming;

	private final String instruction;

	private boolean shareState;

	private final ObjectMapper objectMapper = new ObjectMapper();

	private CompileConfig parentCompileConfig;

	private final int streamingQueueCapacity;

	private final Duration connectTimeout;

	private final Duration responseTimeout;

	private final Scheduler ioScheduler;


	public A2aNodeActionWithConfig(AgentCardWrapper agentCard, String agentName, boolean includeContents, String outputKeyToParent, String instruction, boolean streaming) {
		this(agentCard, agentName, includeContents, outputKeyToParent, instruction, streaming, false, null,
				DEFAULT_STREAMING_QUEUE_CAPACITY, DEFAULT_CONNECT_TIMEOUT, DEFAULT_RESPONSE_TIMEOUT,
				DEFAULT_IO_SCHEDULER);
	}

	public A2aNodeActionWithConfig(AgentCardWrapper agentCard, String agentName, boolean includeContents, String outputKeyToParent, String instruction, boolean streaming, boolean shareState, CompileConfig compileConfig) {
		this(agentCard, agentName, includeContents, outputKeyToParent, instruction, streaming, shareState, compileConfig,
				DEFAULT_STREAMING_QUEUE_CAPACITY, DEFAULT_CONNECT_TIMEOUT, DEFAULT_RESPONSE_TIMEOUT,
				DEFAULT_IO_SCHEDULER);
	}

	A2aNodeActionWithConfig(AgentCardWrapper agentCard, String agentName, boolean includeContents,
			String outputKeyToParent, String instruction, boolean streaming, boolean shareState,
			CompileConfig compileConfig, int streamingQueueCapacity, Duration connectTimeout, Duration responseTimeout,
			Scheduler ioScheduler) {
		this.agentName = agentName;
		this.agentCard = agentCard;
		this.includeContents = includeContents;
		this.outputKeyToParent = outputKeyToParent;
		this.streaming = streaming;
		this.instruction = instruction;
		this.shareState = shareState;
		this.parentCompileConfig = compileConfig;
		this.streamingQueueCapacity = streamingQueueCapacity > 0 ? streamingQueueCapacity
				: DEFAULT_STREAMING_QUEUE_CAPACITY;
		this.connectTimeout = (connectTimeout != null && !connectTimeout.isNegative() && !connectTimeout.isZero())
				? connectTimeout : DEFAULT_CONNECT_TIMEOUT;
		this.responseTimeout = (responseTimeout != null && !responseTimeout.isNegative() && !responseTimeout.isZero())
				? responseTimeout : DEFAULT_RESPONSE_TIMEOUT;
		this.ioScheduler = ioScheduler != null ? ioScheduler : DEFAULT_IO_SCHEDULER;
	}

	@Override
	public Map<String, Object> apply(OverAllState state, RunnableConfig config) throws Exception {
		RunnableConfig subGraphRunnableConfig = getSubGraphRunnableConfig(config);
		if (streaming) {
			String requestPayload = buildSendStreamingMessageRequest(state, subGraphRunnableConfig);
			Flux<GraphResponse<NodeOutput>> flux = createStreamingFlux(requestPayload, state);
			return Map.of(StringUtils.hasLength(this.outputKeyToParent) ? this.outputKeyToParent : "messages", flux);
		}
		else {
			String requestPayload = buildSendMessageRequest(state, subGraphRunnableConfig);
			String resultText = sendMessageToServer(this.agentCard, requestPayload);
			Map<String, Object> resultMap = autoDetectAndParseResponse(resultText);
			Map<String, Object> result = (Map<String, Object>) resultMap.get("result");
			String responseText = extractResponseText(result);
			return Map.of(this.outputKeyToParent, responseText);
		}
	}

	private RunnableConfig getSubGraphRunnableConfig(RunnableConfig config) {
		if (shareState) {
			return config;
		}
		return RunnableConfig.builder(config)
				.threadId(config.threadId()
						.map(threadId -> format("%s_%s", threadId, subGraphId()))
						.orElseGet(this::subGraphId))
				.nextNode(null)
				.checkPointId(null)
				.build();
	}

	public String subGraphId() {
		return format("subgraph_%s", agentCard.name());
	}

	/**
	 * Converts this AsyncGenerator to a Project Reactor Flux. This method provides
	 * forward compatibility for converting AsyncGenerator to reactive streams.
	 * @return a Flux that emits the elements from this AsyncGenerator
	 */
	private <E> Flux<GraphResponse<E>> toFlux(AsyncGenerator<E> generator) {
		return Flux.create(sink -> {
			Disposable disposable = Schedulers.boundedElastic().schedule(() -> drainGenerator(generator, sink));
			Runnable cleanup = () -> {
				disposable.dispose();
				closeGeneratorQuietly(generator);
			};
			sink.onCancel(cleanup::run);
			sink.onDispose(cleanup::run);
		});
	}

	private <E> void drainGenerator(AsyncGenerator<E> generator, FluxSink<GraphResponse<E>> sink) {
		while (!sink.isCancelled()) {
			final AsyncGenerator.Data<E> data;
			try {
				data = generator.next();
			}
			catch (Exception ex) {
				sink.error(ex);
				return;
			}

			if (data.isDone()) {
				data.resultValue().ifPresent(result -> {
					if (!sink.isCancelled()) {
						sink.next(GraphResponse.done(result));
					}
				});
				if (!sink.isCancelled()) {
					sink.complete();
				}
				return;
			}

			var future = data.getData();
			if (future == null) {
				sink.error(new IllegalStateException("AsyncGenerator data is null without completion signal"));
				return;
			}

			if (future.isDone()) {
				try {
					E value = future.join();
					if (!sink.isCancelled()) {
						sink.next(GraphResponse.of(value));
					}
				}
				catch (Exception ex) {
					sink.error(unwrapCompletionException(ex));
					return;
				}
				continue;
			}

			future.whenComplete((value, throwable) -> {
				if (sink.isCancelled()) {
					return;
				}

				if (throwable != null) {
					Throwable actual = unwrapCompletionException(throwable);
					sink.error(actual);
					return;
				}

				if (!sink.isCancelled()) {
					sink.next(GraphResponse.of(value));
				}

				drainGenerator(generator, sink);
			});
			return;
		}
	}

	private Throwable unwrapCompletionException(Throwable throwable) {
		if (throwable instanceof java.util.concurrent.CompletionException completionException
				&& completionException.getCause() != null) {
			return completionException.getCause();
		}
		return throwable;
	}

	/**
	 * Create a demand-driven streaming {@link Flux} backed by a single dedicated I/O
	 * task. Reads from the upstream HTTP/SSE response only when downstream demand exists,
	 * aborts the in-flight HTTP request and stream immediately on cancel or {@code [DONE]},
	 * and emits exactly one terminal {@link GraphResponse#done(Object)} signal.
	 */
	private Flux<GraphResponse<NodeOutput>> createStreamingFlux(String requestPayload, OverAllState state) {
		final String outputKey = StringUtils.hasLength(this.outputKeyToParent) ? this.outputKeyToParent : "messages";

		return Flux.create(sink -> {
			final StringBuilder accumulated = new StringBuilder();
			final AtomicBoolean cancelled = new AtomicBoolean(false);
			final AtomicBoolean completedByDoneMarker = new AtomicBoolean(false);
			final AtomicReference<HttpPost> activePost = new AtomicReference<>();
			final AtomicReference<InputStream> activeStream = new AtomicReference<>();
			final AtomicReference<Disposable> producerDisposable = new AtomicReference<>();
			final AtomicLong requested = new AtomicLong(0L);
			final ReentrantLock demandLock = new ReentrantLock();
			final Condition demandOrCancel = demandLock.newCondition();

			Runnable signalDemandOrCancel = () -> {
				demandLock.lock();
				try {
					demandOrCancel.signalAll();
				}
				finally {
					demandLock.unlock();
				}
			};

			Runnable cancelAction = () -> {
				if (cancelled.compareAndSet(false, true)) {
					signalDemandOrCancel.run();
					HttpPost post = activePost.getAndSet(null);
					if (post != null) {
						post.cancel();
					}
					InputStream stream = activeStream.getAndSet(null);
					closeQuietly(stream);
					Disposable disposable = producerDisposable.getAndSet(null);
					if (disposable != null) {
						disposable.dispose();
					}
				}
			};

			sink.onRequest(n -> {
				if (n > 0) {
					addDemand(requested, n);
					signalDemandOrCancel.run();
				}
			});
			sink.onCancel(cancelAction::run);
			sink.onDispose(cancelAction::run);

			Disposable scheduled = this.ioScheduler.schedule(() -> {
				boolean terminatedByInterrupt = false;
				try {
					if (!awaitPositiveDemand(requested, cancelled, sink, demandLock, demandOrCancel)) {
						return;
					}
					String baseUrl = resolveAgentBaseUrl(this.agentCard);
					if (baseUrl == null || baseUrl.isBlank()) {
						StreamingOutput errorOutput = buildStreamingOutput("Error: AgentCard.url is empty", state);
						emitWithDemand(sink, GraphResponse.of(errorOutput), requested, cancelled, demandLock,
								demandOrCancel);
						return;
					}

					try (CloseableHttpClient httpClient = createHttpClient()) {
						HttpPost post = new HttpPost(baseUrl);
						post.setHeader("Content-Type", "application/json");
						post.setHeader("Accept", "text/event-stream");
						post.setEntity(new StringEntity(requestPayload, ContentType.APPLICATION_JSON));
						activePost.set(post);
						if (cancelled.get() || sink.isCancelled()) {
							post.cancel();
							return;
						}

						httpClient.execute(post, response -> {
							if (cancelled.get() || sink.isCancelled()) {
								return null;
							}
							int statusCode = response.getCode();
							if (statusCode != 200) {
								StreamingOutput errorOutput = buildStreamingOutput(
										"HTTP request failed, status: " + statusCode, state);
								emitWithDemand(sink, GraphResponse.of(errorOutput), requested, cancelled, demandLock,
										demandOrCancel);
								return null;
							}

							HttpEntity entity = response.getEntity();
							if (entity == null) {
								StreamingOutput errorOutput = buildStreamingOutput("Empty HTTP entity", state);
								emitWithDemand(sink, GraphResponse.of(errorOutput), requested, cancelled, demandLock,
										demandOrCancel);
								return null;
							}

							String contentType = entity.getContentType() != null ? entity.getContentType() : "";
							boolean isEventStream = contentType.contains("text/event-stream");

							if (isEventStream) {
								InputStream rawStream = entity.getContent();
								activeStream.set(rawStream);
								if (cancelled.get() || sink.isCancelled()) {
									post.cancel();
									closeQuietly(activeStream.getAndSet(null));
									return null;
								}
								try (BufferedReader reader = new BufferedReader(
										new InputStreamReader(rawStream, StandardCharsets.UTF_8))) {
									String line;
									while (!cancelled.get() && !sink.isCancelled()) {
										if (!awaitPositiveDemand(requested, cancelled, sink, demandLock,
												demandOrCancel)) {
											post.cancel();
											break;
										}
										line = reader.readLine();
										if (line == null) {
											break;
										}
										String trimmed = line.trim();
										if (!trimmed.startsWith("data:")) {
											continue;
										}
										String jsonContent = trimmed.substring(5).trim();
										if ("[DONE]".equals(jsonContent)) {
											// Abort the exchange immediately so keep-alive SSE servers do not block
											// response entity draining in BufferedReader.close() / execute().
											completedByDoneMarker.set(true);
											post.cancel();
											break;
										}
										try {
											Map<String, Object> parsed = JSON.parseObject(jsonContent,
													new TypeReference<Map<String, Object>>() {
													});
											Map<String, Object> result = (Map<String, Object>) parsed.get("result");
											if (result != null) {
												String text = extractResponseText(result);
												if (text != null && !text.isEmpty()) {
													accumulated.append(text);
													if (!emitWithDemand(sink,
															GraphResponse.of(buildStreamingOutput(text, state)),
															requested, cancelled, demandLock, demandOrCancel)) {
														post.cancel();
														break;
													}
												}
											}
										}
										catch (Exception ignore) {
										}
									}
								}
								finally {
									activeStream.set(null);
								}
							}
							else {
								// Non-SSE: read the full body and emit a single output
								String body = EntityUtils.toString(entity, "UTF-8");
								try {
									Map<String, Object> resultMap = JSON.parseObject(body,
											new TypeReference<Map<String, Object>>() {
											});
									Map<String, Object> result = (Map<String, Object>) resultMap.get("result");
									String text = extractResponseText(result);
									if (text != null && !text.isEmpty()) {
										accumulated.append(text);
										emitWithDemand(sink, GraphResponse.of(buildStreamingOutput(text, state)),
												requested, cancelled, demandLock, demandOrCancel);
									}
								}
								catch (Exception ex) {
									emitWithDemand(sink,
											GraphResponse.of(buildStreamingOutput("Error: " + ex.getMessage(), state)),
											requested, cancelled, demandLock, demandOrCancel);
								}
							}

							return null;
						});
					}
				}
				catch (Exception e) {
					if (Thread.currentThread().isInterrupted()) {
						terminatedByInterrupt = true;
					}
					if (!cancelled.get() && !sink.isCancelled() && !completedByDoneMarker.get()) {
						StreamingOutput errorOutput = buildStreamingOutput("Error: " + e.getMessage(), state);
						if (!terminatedByInterrupt) {
							emitWithDemand(sink, GraphResponse.of(errorOutput), requested, cancelled, demandLock,
									demandOrCancel);
						}
						else {
							sink.next(GraphResponse.of(errorOutput));
						}
					}
				}
				finally {
					activeStream.set(null);
					activePost.set(null);
					if (!cancelled.get() && !sink.isCancelled()) {
						boolean interrupted = terminatedByInterrupt || Thread.currentThread().isInterrupted();
						if (interrupted) {
							// Producer was externally interrupted without downstream cancellation:
							// emit terminal done + complete so the downstream Flux never hangs.
							sink.next(GraphResponse.done(Map.of(outputKey, accumulated.toString())));
							sink.complete();
						}
						else if (emitWithDemand(sink, GraphResponse.done(Map.of(outputKey, accumulated.toString())),
								requested, cancelled, demandLock, demandOrCancel)) {
							sink.complete();
						}
					}
				}
			});
			producerDisposable.set(scheduled);
			if (cancelled.get() || sink.isCancelled()) {
				scheduled.dispose();
			}
		});
	}

	private static void addDemand(AtomicLong requested, long n) {
		while (true) {
			long current = requested.get();
			if (current == Long.MAX_VALUE) {
				return;
			}
			long updated = current + n;
			if (updated < 0L) {
				updated = Long.MAX_VALUE;
			}
			if (requested.compareAndSet(current, updated)) {
				return;
			}
		}
	}

	private static boolean awaitPositiveDemand(AtomicLong requested, AtomicBoolean cancelled,
			FluxSink<GraphResponse<NodeOutput>> sink, ReentrantLock lock, Condition demandOrCancel) {
		if (requested.get() > 0L) {
			return !cancelled.get() && !sink.isCancelled();
		}
		lock.lock();
		try {
			while (requested.get() <= 0L && !cancelled.get() && !sink.isCancelled()) {
				demandOrCancel.await();
			}
			return !cancelled.get() && !sink.isCancelled();
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return false;
		}
		finally {
			lock.unlock();
		}
	}

	private static boolean emitWithDemand(FluxSink<GraphResponse<NodeOutput>> sink, GraphResponse<NodeOutput> item,
			AtomicLong requested, AtomicBoolean cancelled, ReentrantLock lock, Condition demandOrCancel) {
		while (true) {
			if (!awaitPositiveDemand(requested, cancelled, sink, lock, demandOrCancel)) {
				return false;
			}
			long current = requested.get();
			if (current <= 0L) {
				continue;
			}
			if (current == Long.MAX_VALUE || requested.compareAndSet(current, current - 1L)) {
				if (cancelled.get() || sink.isCancelled()) {
					return false;
				}
				sink.next(item);
				return true;
			}
		}
	}

	private CloseableHttpClient createHttpClient() {
		Timeout connect = Timeout.ofMilliseconds(this.connectTimeout.toMillis());
		Timeout response = Timeout.ofMilliseconds(this.responseTimeout.toMillis());
		ConnectionConfig connectionConfig = ConnectionConfig.custom()
			.setConnectTimeout(connect)
			.setSocketTimeout(response)
			.build();
		PoolingHttpClientConnectionManager connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
			.setDefaultConnectionConfig(connectionConfig)
			.build();
		RequestConfig requestConfig = RequestConfig.custom()
			.setConnectionRequestTimeout(connect)
			.setResponseTimeout(response)
			.build();
		return HttpClients.custom()
			.setConnectionManager(connectionManager)
			.setDefaultRequestConfig(requestConfig)
			.build();
	}

	private boolean enqueueWithBackpressure(BlockingQueue<AsyncGenerator.Data<NodeOutput>> queue,
			AsyncGenerator.Data<NodeOutput> data, AtomicBoolean cancelled) {
		while (!cancelled.get() && !Thread.currentThread().isInterrupted()) {
			try {
				if (queue.offer(data, ENQUEUE_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
					return true;
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
		return false;
	}

	private static void closeGeneratorQuietly(AsyncGenerator<?> generator) {
		if (generator instanceof AutoCloseable closeable) {
			closeQuietly(closeable);
		}
	}

	private static void closeQuietly(AutoCloseable closeable) {
		if (closeable == null) {
			return;
		}
		try {
			closeable.close();
		}
		catch (Exception ignore) {
		}
	}

	private static final class CancellableAsyncGenerator<E> extends AsyncGeneratorQueue.Generator<E>
			implements AutoCloseable {

		private final Runnable onCancel;

		CancellableAsyncGenerator(BlockingQueue<Data<E>> queue, Runnable onCancel) {
			super(queue);
			this.onCancel = onCancel;
		}

		@Override
		public void close() {
			this.onCancel.run();
		}

	}

	/**
	 * Check whether the given text looks like an SSE response.
	 */
	private boolean isSSEResponse(String responseText) {
		return responseText.contains("data: ");
	}

	/**
	 * Create a streaming generator for SSE-formatted text.
	 */
	private AsyncGenerator<NodeOutput> createSseStreamingGenerator(String sseResponseText, OverAllState state) {
		// Use the new real-time streaming method
		return createRealTimeSseStreamingGenerator(sseResponseText, state);
	}

	/**
	 * Create a real-time SSE streaming generator (recommended). This method starts
	 * processing SSE data immediately and pushes chunks as they arrive.
	 */
	private AsyncGenerator<NodeOutput> createRealTimeSseStreamingGenerator(String sseResponseText, OverAllState state) {
		BlockingQueue<AsyncGenerator.Data<NodeOutput>> queue = new LinkedBlockingQueue<>(this.streamingQueueCapacity);
		final String outputKey = StringUtils.hasLength(this.outputKeyToParent) ? this.outputKeyToParent : "messages";
		final StringBuilder accumulated = new StringBuilder();
		final AtomicBoolean cancelled = new AtomicBoolean(false);
		final AtomicReference<Disposable> producerDisposable = new AtomicReference<>();

		Runnable cancelAction = () -> {
			if (cancelled.compareAndSet(false, true)) {
				Disposable disposable = producerDisposable.getAndSet(null);
				if (disposable != null) {
					disposable.dispose();
				}
				queue.clear();
				queue.offer(AsyncGenerator.Data.done());
			}
		};

		// Start async processing immediately on the dedicated I/O scheduler
		Disposable scheduled = this.ioScheduler.schedule(() -> {
			try {
				// Process SSE response line by line to achieve true streaming
				String[] lines = sseResponseText.split("\n");

				for (String line : lines) {
					if (cancelled.get()) {
						break;
					}
					line = line.trim();
					if (line.startsWith("data: ")) {
						try {
							String jsonContent = line.substring(6); // remove "data: "
							// prefix

							// End marker
							if ("[DONE]".equals(jsonContent)) {
								break;
							}

							Map<String, Object> parsed = JSON.parseObject(jsonContent,
									new TypeReference<Map<String, Object>>() {
									});
							Map<String, Object> result = (Map<String, Object>) parsed.get("result");

							if (result != null) {
								StreamingOutput streamingOutput = createStreamingOutputFromResult(result, state);
								if (streamingOutput != null) {
									if (!enqueueWithBackpressure(queue, AsyncGenerator.Data.of(streamingOutput),
											cancelled)) {
										break;
									}
								}
							}
						}
						catch (Exception e) {
							// Ignore parse errors and continue
							continue;
						}
					}
				}
			}
			catch (Exception e) {
				if (!cancelled.get()) {
					// On error, emit an error message before signaling completion
					StreamingOutput errorOutput = buildStreamingOutput("Error: " + e.getMessage(), state);
					enqueueWithBackpressure(queue, AsyncGenerator.Data.of(errorOutput), cancelled);
				}
			}
			finally {
				if (!cancelled.get()) {
					enqueueWithBackpressure(queue, AsyncGenerator.Data.done(Map.of(outputKey, accumulated.toString())),
							cancelled);
				}
			}
		});
		producerDisposable.set(scheduled);
		if (cancelled.get()) {
			scheduled.dispose();
		}

		return new CancellableAsyncGenerator<>(queue, cancelAction);
	}

	/**
	 * Create a single-output streaming generator (for non-SSE responses).
	 */
	private AsyncGenerator<NodeOutput> createSingleStreamingGenerator(String responseText, OverAllState state) {
		BlockingQueue<AsyncGenerator.Data<NodeOutput>> queue = new LinkedBlockingQueue<>(10);
		final String outputKey = StringUtils.hasLength(this.outputKeyToParent) ? this.outputKeyToParent : "messages";
		final StringBuilder accumulated = new StringBuilder();

		try {
			Map<String, Object> resultMap = JSON.parseObject(responseText, new TypeReference<Map<String, Object>>() {
			});
			Map<String, Object> result = (Map<String, Object>) resultMap.get("result");
			String responseText2 = extractResponseText(result);

			if (responseText2 != null && !responseText2.isEmpty()) {
				accumulated.append(responseText2);
				StreamingOutput streamingOutput = buildStreamingOutput(responseText2, state);
				queue.add(AsyncGenerator.Data.of(streamingOutput));
			}
		}
		catch (Exception e) {
			// On parse failure, emit an error message
			StreamingOutput errorOutput = buildStreamingOutput("Error: " + e.getMessage(), state);
			queue.add(AsyncGenerator.Data.of(errorOutput));
		}

		// Signal completion with final result value
		queue.add(AsyncGenerator.Data.done(Map.of(outputKey, accumulated.toString())));

		return new AsyncGeneratorQueue.Generator<>(queue);
	}

	/**
	 * Build a {@link StreamingOutput} for an A2A remote response chunk.
	 *
	 * <p>
	 * The plain {@code (originData, node, agentName, state)} constructor leaves {@code message},
	 * {@code chunk} and {@code outputType} unset, so the serialized streaming event is empty
	 * ({@code data:{}}). The studio chat UI renders streaming text from the {@code chunk} /
	 * {@code message} fields, so A2A remote-agent replies were never displayed. Wrapping the text
	 * in an {@link AssistantMessage} populates both {@code message} and {@code chunk}, and tagging
	 * the event {@link OutputType#AGENT_MODEL_STREAMING} restores the metadata expected by
	 * downstream consumers of {@link StreamingOutput#getOutputType()}. See gh-4760.
	 */
	private StreamingOutput<?> buildStreamingOutput(String text, OverAllState state) {
		return new StreamingOutput<>(new AssistantMessage(text), text, "a2aNode", agentName, state,
				OutputType.AGENT_MODEL_STREAMING);
	}

	/**
	 * Create a StreamingOutput from the parsed result map.
	 */
	private StreamingOutput createStreamingOutputFromResult(Map<String, Object> result, OverAllState state) {
		String text = extractResponseText(result);
		if (text != null && !text.isEmpty()) {
			return buildStreamingOutput(text, state);
		}
		return null;
	}

//	/**
//	 * Get the streaming generator (similar to LlmNode.stream).
//	 */
//	public Flux<NodeOutput> stream(OverAllState state) throws Exception {
//		if (!this.streaming) {
//			throw new IllegalStateException("Streaming is not enabled for this A2aNode");
//		}
//		AsyncGenerator<NodeOutput> generator = createStreamingGenerator(state);
//		Flux<GraphResponse<NodeOutput>> graphResponseFlux = toFlux(generator);
//
//		// Convert Flux<GraphResponse<NodeOutput>> to Flux<NodeOutput>
//		return graphResponseFlux.filter(graphResponse -> !graphResponse.isDone()) // Filter out completion signals
//			.map(graphResponse -> {
//				try {
//					return graphResponse.getOutput().join();
//				}
//				catch (Exception e) {
//					throw new RuntimeException("Error extracting output from GraphResponse", e);
//				}
//			});
//	}

//	/**
//	 * Get the non-streaming result (similar to LlmNode.call).
//	 */
//	public String call(OverAllState state) throws Exception {
//		String requestPayload = buildSendMessageRequest(state, this.inputKeyFromParent);
//		String resultText = sendMessageToServer(this.agentCard, requestPayload);
//		Map<String, Object> resultMap = autoDetectAndParseResponse(resultText);
//		Map<String, Object> result = (Map<String, Object>) resultMap.get("result");
//		return extractResponseText(result);
//	}

	/**
	 * Auto-detect response format and parse accordingly.
	 * @param responseText The raw response text
	 * @return Parsed result map
	 */
	private Map<String, Object> autoDetectAndParseResponse(String responseText) {
		if (responseText.contains("data: ")) {
			return parseStreamingResponse(responseText);
		}
		else {
			// Standard JSON response
			return JSON.parseObject(responseText, new TypeReference<Map<String, Object>>() {
			});
		}
	}

	/**
	 * Parse streaming response in Server-Sent Events (SSE) format.
	 * @param responseText The raw SSE response text
	 * @return Parsed result map
	 */
	private Map<String, Object> parseStreamingResponse(String responseText) {
		String[] lines = responseText.split("\n");
		Map<String, Object> lastResult = null;
		for (String line : lines) {
			line = line.trim();
			if (line.startsWith("data: ")) {
				String jsonContent = line.substring(6); // remove "data: " prefix
				try {
					Map<String, Object> parsed = JSON.parseObject(jsonContent,
							new TypeReference<Map<String, Object>>() {
							});
					Map<String, Object> result = (Map<String, Object>) parsed.get("result");
					if (result != null) {
						if (result.containsKey("artifact") || lastResult == null) {
							lastResult = result;
						}
					}
				}
				catch (Exception e) {
					continue;
				}
			}
		}

		if (lastResult == null) {
			throw new IllegalStateException("Failed to parse any valid result from streaming response");
		}
		Map<String, Object> resultMap = new HashMap<>();
		resultMap.put("result", lastResult);
		return resultMap;
	}

	private String extractResponseText(Map<String, Object> result) {
		if (result == null) {
			throw new IllegalStateException("Result is null, cannot extract response text");
		}

		if ("status-update".equals(result.get("kind"))) {
			Map<String, Object> status = (Map<String, Object>) result.get("status");
			if (status != null) {
				String state = (String) status.get("state");
				if ("completed".equals(state)) {
					return "";
				}
				else if ("processing".equals(state)) {
					return "";
				}
				else if ("failed".equals(state)) {
					return "";
				}
				else if ("working".equals(state)) {
					Map<String, Object> message = (Map<String, Object>) status.get("message");
					if (message != null && message.containsKey("parts")) {
						List<Object> parts = (List<Object>) message.get("parts");
						if (parts != null && !parts.isEmpty()) {
							Map<String, Object> lastPart = (Map<String, Object>) parts.get(parts.size() - 1);
							if (lastPart != null) {
								String text = (String) lastPart.get("text");
								if (text != null) {
									return text;
								}
							}
						}
					}
					return "";
				}
				else if ("submitted".equals(state)) {
					// submitted is the initial state when a task is created, should be ignored
					return "";
				}
				else if ("canceled".equals(state)) {
					// canceled state should be ignored
					return "";
				}
				else {
					return "Agent State: " + state;
				}
			}
			return "";
		}

		if ("artifact-update".equals(result.get("kind"))) {
			Map<String, Object> artifact = (Map<String, Object>) result.get("artifact");
			if (artifact != null && artifact.containsKey("parts")) {
				List<Object> parts = (List<Object>) artifact.get("parts");
				if (parts != null && !parts.isEmpty()) {
					StringBuilder responseBuilder = new StringBuilder();
					for (Object part : parts) {
						if (part instanceof Map) {
							String text = (String) ((Map<String, Object>) part).get("text");
							if (text != null) {
								responseBuilder.append(text);
							}
						}
					}
					String response = responseBuilder.toString();
					if (!response.isEmpty()) {
						return response;
					}
				}
			}
			return "";
		}
		if (result.containsKey("artifacts")) {
			List<Object> artifacts = (List<Object>) result.get("artifacts");
			if (artifacts != null && !artifacts.isEmpty()) {
				StringBuilder responseBuilder = new StringBuilder();
				for (Object artifact : artifacts) {
					if (artifact instanceof Map) {
						List<Object> parts = (List<Object>) ((Map<String, Object>) artifact).get("parts");
						if (parts != null) {
							for (Object part : parts) {
								if (part instanceof Map) {
									String text = (String) ((Map<String, Object>) part).get("text");
									if (text != null) {
										responseBuilder.append(text);
									}
								}
							}
						}
					}
				}
				String response = responseBuilder.toString();
				if (!response.isEmpty()) {
					return response;
				}
			}
		}
		if (result.containsKey("parts")) {
			List<Object> parts = (List<Object>) result.get("parts");
			if (parts != null && !parts.isEmpty()) {
				Map<String, Object> lastPart = (Map<String, Object>) parts.get(parts.size() - 1);
				if (lastPart != null) {
					String text = (String) lastPart.get("text");
					if (text != null) {
						return text;
					}
				}
			}
		}
		if (result.containsKey("message")) {
			Map<String, Object> message = (Map<String, Object>) result.get("message");
			if (message != null && message.containsKey("parts")) {
				List<Object> parts = (List<Object>) message.get("parts");
				if (parts != null && !parts.isEmpty()) {
					Map<String, Object> lastPart = (Map<String, Object>) parts.get(parts.size() - 1);
					if (lastPart != null) {
						String text = (String) lastPart.get("text");
						if (text != null) {
							return text;
						}
					}
				}
			}
		}
		throw new IllegalStateException("No valid text content found in result: " + result);
	}

	/**
	 * Build the JSON-RPC request payload to send to the A2A server.
	 * @param state Parent state
	 * @return JSON string payload (e.g., JSON-RPC params)
	 */
	private String buildSendMessageRequest(OverAllState state, RunnableConfig config) {
		Object textValue = getEffectiveInstruction(state);
		String text = String.valueOf(textValue);

		String id = UUID.randomUUID().toString();
		String messageId = UUID.randomUUID().toString().replace("-", "");

		Map<String, Object> part = Map.of("kind", "text", "text", text);

		Map<String, Object> message = new HashMap<>();
		message.put("kind", "message");
		message.put("messageId", messageId);
		message.put("parts", List.of(part));
		message.put("role", "user");

		Map<String, Object> params = new HashMap<>();
		params.put("message", message);

		Map<String, Object> metadata = new HashMap<>();
		config.threadId().ifPresent(threadId -> metadata.put("threadId", threadId));
		// FIXME, the key 'userId' should be configurable
		config.metadata("userId").ifPresent(userId -> metadata.put("userId", userId));
		params.put("metadata", metadata);

		Map<String, Object> root = new HashMap<>();
		root.put("id", id);
		root.put("jsonrpc", "2.0");
		root.put("method", "message/send");
		root.put("params", params);

		try {
			return objectMapper.writeValueAsString(root);
		}
		catch (Exception e) {
			throw new IllegalStateException("Failed to build JSON-RPC payload", e);
		}
	}

	/**
	 * Build the JSON-RPC streaming request payload (method: message/stream).
	 * @param state Parent state
	 * @return JSON string payload for streaming
	 */
	private String buildSendStreamingMessageRequest(OverAllState state, RunnableConfig config) {
		Object textValue = getEffectiveInstruction(state);
		String text = String.valueOf(textValue);

		String id = UUID.randomUUID().toString();
		String messageId = UUID.randomUUID().toString().replace("-", "");

		Map<String, Object> part = Map.of("kind", "text", "text", text);

		Map<String, Object> message = new HashMap<>();
		message.put("kind", "message");
		message.put("messageId", messageId);
		message.put("parts", List.of(part));
		message.put("role", "user");

		Map<String, Object> params = new HashMap<>();
		params.put("message", message);

		Map<String, Object> metadata = new HashMap<>();
		config.threadId().ifPresent(threadId -> metadata.put("threadId", threadId));
		// FIXME, the key 'userId' should be configurable
		config.metadata("userId").ifPresent(userId -> metadata.put("userId", userId));
		params.put("metadata", metadata);

		Map<String, Object> root = new HashMap<>();
		root.put("id", id);
		root.put("jsonrpc", "2.0");
		root.put("method", "message/stream");
		root.put("params", params);

		try {
			return objectMapper.writeValueAsString(root);
		}
		catch (Exception e) {
			throw new IllegalStateException("Failed to build JSON-RPC streaming payload", e);
		}
	}

	private String getEffectiveInstruction(OverAllState state) {
		if (StringUtils.hasLength(this.instruction)) {
			PromptTemplate template = PromptTemplate.builder().template(this.instruction).build();
			return template.render(state.data());
		} else if (!shareState || (shareState && state.value("messages").isEmpty())) {
			throw new IllegalStateException("Instruction is empty and shareState is false");
		}
		return "";
	}

	/**
	 * Send the request to the remote A2A server and return the non-streaming response.
	 * @param agentCard Agent card (source for server URL/metadata)
	 * @param requestPayload JSON string payload built by buildSendMessageRequest
	 * @return Response body as string
	 */
	private String sendMessageToServer(AgentCardWrapper agentCard, String requestPayload) throws Exception {
		String baseUrl = resolveAgentBaseUrl(agentCard);
		if (baseUrl == null || baseUrl.isBlank()) {
			throw new IllegalStateException("AgentCard.url is empty");
		}

		try (CloseableHttpClient httpClient = createHttpClient()) {
			HttpPost post = new HttpPost(baseUrl);
			post.setHeader("Content-Type", "application/json");
			post.setEntity(new StringEntity(requestPayload, ContentType.APPLICATION_JSON));

			return httpClient.execute(post, response -> {
				int statusCode = response.getCode();
				if (statusCode != 200) {
					throw new IllegalStateException("HTTP request failed, status: " + statusCode);
				}
				HttpEntity entity = response.getEntity();
				if (entity == null) {
					throw new IllegalStateException("Empty HTTP entity");
				}
				return EntityUtils.toString(entity, "UTF-8");
			});
		}
	}

	/**
	 * Resolve base URL from the AgentCard.
	 */
	private String resolveAgentBaseUrl(AgentCardWrapper agentCard) {
		return agentCard.url();
	}

}
