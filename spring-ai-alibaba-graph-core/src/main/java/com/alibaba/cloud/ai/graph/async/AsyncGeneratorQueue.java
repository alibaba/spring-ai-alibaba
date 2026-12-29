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
package com.alibaba.cloud.ai.graph.async;

import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static java.util.concurrent.ForkJoinPool.commonPool;

/**
 * Represents a queue-based asynchronous generator.
 */
@Deprecated
public class AsyncGeneratorQueue {

	/**
	 * Inner class to generate asynchronous elements from the queue.
	 *
	 * @param <E> the type of elements in the queue
	 */
	public static class Generator<E> implements AsyncGenerator<E> {

		private static final long POLL_INTERVAL_MILLIS = 10L;

		volatile Data<E> isEnd = null;

		final BlockingQueue<Data<E>> queue;

		private final AtomicBoolean producerFinished = new AtomicBoolean(false);

		private final AtomicReference<Data<E>> terminalError = new AtomicReference<>();

		private final AtomicReference<Data<E>> terminalDone = new AtomicReference<>();

		/**
		 * Constructs a Generator with the specified queue.
		 * @param queue the blocking queue to generate elements from
		 */
		public Generator(BlockingQueue<Data<E>> queue) {
			this.queue = queue;
		}

		public BlockingQueue<Data<E>> queue() {
			return queue;
		}

		void markError(Data<E> errorData) {
			this.terminalError.compareAndSet(null, errorData);
		}

		void markDone(Data<E> doneData) {
			this.terminalDone.compareAndSet(null, doneData != null ? doneData : Data.done());
			this.producerFinished.set(true);
		}

		/**
		 * Retrieves the next element from the queue asynchronously.
		 * @return the next element from the queue
		 */
		@Override
		public synchronized Data<E> next() {
			while (isEnd == null) {
				// Observe completion before polling so a final enqueue cannot be skipped.
				boolean finished = producerFinished.get();
				Data<E> value = queue.poll();
				if (value != null) {
					if (value.isDone()) {
						isEnd = value;
					}
					return value;
				}
				if (finished) {
					Data<E> error = terminalError.getAndSet(null);
					if (error != null) {
						return error;
					}
					Data<E> done = terminalDone.get();
					isEnd = done != null ? done : Data.done();
					return isEnd;
				}
				try {
					Data<E> awaited = queue.poll(POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
					if (awaited != null) {
						if (awaited.isDone()) {
							isEnd = awaited;
						}
						return awaited;
					}
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					isEnd = Data.done();
					return isEnd;
				}
			}
			return isEnd;
		}

	}

	/**
	 * Creates an AsyncGenerator from the provided blocking queue and consumer.
	 * @param <E> the type of elements in the queue
	 * @param <Q> the type of blocking queue
	 * @param queue the blocking queue to generate elements from
	 * @param consumer the consumer for processing elements from the queue
	 * @return an AsyncGenerator instance
	 */
	public static <E, Q extends BlockingQueue<AsyncGenerator.Data<E>>> AsyncGenerator<E> of(Q queue,
			Consumer<Q> consumer) {
		return of(queue, consumer, commonPool());
	}

	/**
	 * Creates an AsyncGenerator from the provided queue, executor, and consumer.
	 * @param <E> the type of elements in the queue
	 * @param <Q> the type of blocking queue
	 * @param queue the blocking queue to generate elements from
	 * @param consumer the consumer for processing elements from the queue
	 * @param executor the executor for asynchronous processing
	 * @return an AsyncGenerator instance
	 */
	public static <E, Q extends BlockingQueue<AsyncGenerator.Data<E>>> AsyncGenerator<E> of(Q queue,
			Consumer<Q> consumer, Executor executor) {
		Objects.requireNonNull(queue);
		Objects.requireNonNull(executor);
		Objects.requireNonNull(consumer);

		Generator<E> generator = new Generator<>(queue);
		executor.execute(() -> {
			try {
				consumer.accept(queue);
			}
			catch (Throwable ex) {
				CompletableFuture<E> error = new CompletableFuture<>();
				error.completeExceptionally(ex);
				generator.markError(AsyncGenerator.Data.of(error));
			}
			finally {
				generator.markDone(AsyncGenerator.Data.done());
			}
		});

		return generator;
	}

}
