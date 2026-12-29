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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncGeneratorQueueBackpressureTest {

	@Test
	@Timeout(5)
	void drainsLastItemWhenProducerFinishesDuringEmptyPoll() {
		AtomicReference<Runnable> producer = new AtomicReference<>();
		BlockingQueue<AsyncGenerator.Data<String>> queue = new LinkedBlockingQueue<>(1) {

			@Override
			public AsyncGenerator.Data<String> poll() {
				AsyncGenerator.Data<String> value = super.poll();
				Runnable task = producer.getAndSet(null);
				if (task != null) {
					task.run();
				}
				return value;
			}

		};
		AsyncGenerator<String> generator = AsyncGeneratorQueue.of(queue, q -> q.add(AsyncGenerator.Data.of("last")),
				producer::set);

		AsyncGenerator.Data<String> last = generator.next();
		assertFalse(last.isDone());
		assertEquals("last", last.getData().join());
		assertTrue(generator.next().isDone());
	}

	@Test
	@Timeout(5)
	void boundedQueueDoesNotDropErrorOrDoneSignalUnderSlowConsumer() {
		BlockingQueue<AsyncGenerator.Data<String>> boundedQueue = new LinkedBlockingQueue<>(1);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			AsyncGenerator<String> generator = AsyncGeneratorQueue.of(boundedQueue, q -> {
				try {
					for (int i = 0; i < 5; i++) {
						q.put(AsyncGenerator.Data.of("item-" + i));
					}
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				throw new IllegalStateException("producer-boom");
			}, executor);

			List<String> received = new ArrayList<>();
			Throwable observedError = null;
			while (true) {
				AsyncGenerator.Data<String> data = generator.next();
				if (data.isDone()) {
					break;
				}
				try {
					received.add(data.getData().join());
				}
				catch (CompletionException ex) {
					observedError = ex.getCause();
				}
			}

			assertEquals(List.of("item-0", "item-1", "item-2", "item-3", "item-4"), received);
			assertInstanceOf(IllegalStateException.class, observedError);
			assertEquals("producer-boom", observedError.getMessage());
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	@Timeout(5)
	void synchronousExecutorWithFullBoundedQueueDoesNotDeadlock() {
		BlockingQueue<AsyncGenerator.Data<String>> boundedQueue = new LinkedBlockingQueue<>(1);
		AsyncGenerator<String> generator = AsyncGeneratorQueue.of(boundedQueue,
				q -> q.add(AsyncGenerator.Data.of("only-item")), Runnable::run);

		AsyncGenerator.Data<String> first = generator.next();
		assertFalse(first.isDone());
		assertEquals("only-item", first.getData().join());

		AsyncGenerator.Data<String> second = generator.next();
		assertTrue(second.isDone());
	}

	@Test
	@Timeout(5)
	void interruptedProducerStillDeliversTerminalDoneSignal() throws Exception {
		BlockingQueue<AsyncGenerator.Data<String>> boundedQueue = new LinkedBlockingQueue<>(1);
		CountDownLatch blockedOnSecondPut = new CountDownLatch(1);
		CountDownLatch producerInterrupted = new CountDownLatch(1);
		AtomicReference<Thread> producerThread = new AtomicReference<>();
		ExecutorService executor = Executors.newSingleThreadExecutor();

		try {
			AsyncGenerator<String> generator = AsyncGeneratorQueue.of(boundedQueue, q -> {
				producerThread.set(Thread.currentThread());
				try {
					q.put(AsyncGenerator.Data.of("item-0"));
					blockedOnSecondPut.countDown();
					q.put(AsyncGenerator.Data.of("item-1"));
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					producerInterrupted.countDown();
				}
			}, executor);

			assertTrue(blockedOnSecondPut.await(2, TimeUnit.SECONDS));
			Thread producer = producerThread.get();
			assertNotNull(producer);
			// Wait until producer blocks on the second put
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			while (producer.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
				Thread.yield();
			}
			producer.interrupt();
			assertTrue(producerInterrupted.await(2, TimeUnit.SECONDS),
					"Producer should observe InterruptedException while blocked on full queue");

			AsyncGenerator.Data<String> first = generator.next();
			assertFalse(first.isDone());
			assertEquals("item-0", first.getData().join());

			AsyncGenerator.Data<String> terminal = generator.next();
			assertTrue(terminal.isDone(), "Consumer must still receive terminal done signal after producer interrupt");
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	@Timeout(5)
	void generatorNextReturnsDoneWhenInterrupted() throws Exception {
		BlockingQueue<AsyncGenerator.Data<String>> emptyQueue = new LinkedBlockingQueue<>(1);
		AsyncGeneratorQueue.Generator<String> generator = new AsyncGeneratorQueue.Generator<>(emptyQueue);
		CountDownLatch started = new CountDownLatch(1);
		AtomicReference<AsyncGenerator.Data<String>> resultRef = new AtomicReference<>();

		Thread consumer = new Thread(() -> {
			started.countDown();
			resultRef.set(generator.next());
		});
		consumer.start();
		try {
			assertTrue(started.await(2, TimeUnit.SECONDS));
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			while (consumer.getState() != Thread.State.TIMED_WAITING && consumer.getState() != Thread.State.WAITING
					&& System.nanoTime() < deadline) {
				Thread.yield();
			}
			consumer.interrupt();
			consumer.join(2_000);

			assertFalse(consumer.isAlive(), "Generator.next() must exit promptly when interrupted");
			assertNotNull(resultRef.get());
			assertTrue(resultRef.get().isDone());
		}
		finally {
			consumer.interrupt();
			consumer.join(1_000);
		}
	}

}
