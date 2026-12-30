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
package com.alibaba.cloud.ai.graph.agent.tools.task;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DefaultTaskRepositoryTest {

	private final ExecutorService executor = Executors.newCachedThreadPool();

	private final DefaultTaskRepository repository = new DefaultTaskRepository(executor);

	@AfterEach
	void tearDown() {
		this.executor.shutdownNow();
	}

	@Test
	void removeTaskCancelsTheRunningTask() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		BackgroundTask task = this.repository.putTask("task-1", () -> block(started));
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

		this.repository.removeTask("task-1");

		assertThat(isCancelled(task)).isTrue();
		assertThat(this.repository.getTask("task-1")).isNull();
	}

	@Test
	void clearCancelsRunningTasks() throws Exception {
		CountDownLatch started = new CountDownLatch(2);
		BackgroundTask first = this.repository.putTask("task-1", () -> block(started));
		BackgroundTask second = this.repository.putTask("task-2", () -> block(started));
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

		this.repository.clear();

		assertThat(isCancelled(first)).isTrue();
		assertThat(isCancelled(second)).isTrue();
		assertThat(this.repository.getTask("task-1")).isNull();
		assertThat(this.repository.getTask("task-2")).isNull();
	}

	@Test
	void putTaskCancelsTheTaskItReplaces() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		BackgroundTask previous = this.repository.putTask("task-1", () -> block(started));
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

		BackgroundTask replacement = this.repository.putTask("task-1", () -> "replacement");

		assertThat(isCancelled(previous)).isTrue();
		assertThat(replacement.waitForCompletion(5000)).isTrue();
		assertThat(replacement.getResult()).isEqualTo("replacement");
		assertThat(this.repository.getTask("task-1")).isSameAs(replacement);
	}

	@Test
	void removeTaskLeavesACompletedResultAlone() throws Exception {
		BackgroundTask task = this.repository.putTask("task-1", () -> "done");
		assertThat(task.waitForCompletion(5000)).isTrue();

		this.repository.removeTask("task-1");

		assertThat(task.getResult()).isEqualTo("done");
		assertThat(task.getError()).isNull();
	}

	private static String block(CountDownLatch started) {
		started.countDown();
		try {
			new CountDownLatch(1).await(10, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return "finished";
	}

	private static boolean isCancelled(BackgroundTask task) {
		return task.getError() instanceof CancellationException;
	}

	@Test
	void removingTaskInterruptsItsWorker() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		this.repository.putTask("running", () -> {
			String result = block(started);
			if (Thread.currentThread().isInterrupted()) {
				interrupted.countDown();
			}
			return result;
		});
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
		this.repository.removeTask("running");
		assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
	}

	@Test
	void rejectedReplacementKeepsTheOldTaskAndRemovalFreesQueueSpace() throws Exception {
		ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
		DefaultTaskRepository tasks = new DefaultTaskRepository(pool);
		CountDownLatch started = new CountDownLatch(1);
		try {
			tasks.putTask("running", () -> block(started));
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			BackgroundTask queued = tasks.putTask("queued", () -> "original");
			assertThatThrownBy(() -> tasks.putTask("queued", () -> "replacement"))
				.isInstanceOf(RejectedExecutionException.class);
			assertThat(tasks.getTask("queued")).isSameAs(queued);
			assertThat(queued.isCompleted()).isFalse();
			tasks.removeTask("queued");
			assertThat(pool.getQueue()).isEmpty();
			assertThat(isCancelled(queued)).isTrue();
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void directHandoffAllowsAParentToWaitForItsChild() throws Exception {
		ThreadPoolExecutor pool = DefaultTaskRepository.createDefaultExecutor();
		pool.setCorePoolSize(1);
		pool.setMaximumPoolSize(2);
		DefaultTaskRepository tasks = new DefaultTaskRepository(pool);
		try {
			var parent = tasks.putTask("parent", () -> {
				var child = tasks.putTask("child", () -> "ready");
				try {
					return child.waitForCompletion(3000) ? child.getResult() : "timeout";
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					return "interrupted";
				}
			});
			assertThat(parent.waitForCompletion(5000)).isTrue();
			assertThat(parent.getResult()).isEqualTo("ready");
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void forcedShutdownCancelsQueuedTasksInAnOwnedExecutor() throws Exception {
		ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
		DefaultTaskRepository tasks = new DefaultTaskRepository(pool, true);
		CountDownLatch started = new CountDownLatch(1);
		try {
			tasks.putTask("running", () -> block(started));
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			var queued = tasks.putTask("queued", () -> "not run");
			var closer = new Thread(() -> {
				Thread.currentThread().interrupt();
				tasks.shutdown();
			});
			closer.start();
			closer.join(5000);
			assertThat(closer.isAlive()).isFalse();
			assertThat(isCancelled(queued)).isTrue();
			assertThat(queued.waitForCompletion(100)).isTrue();
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void defaultPoolBoundsBothWorkersAndPendingTasks() {
		ThreadPoolExecutor pool = DefaultTaskRepository.createDefaultExecutor();
		try {
			assertThat(pool.getMaximumPoolSize()).isPositive().isLessThanOrEqualTo(200);
			assertThat(pool.getQueue().remainingCapacity()).isZero();
		}
		finally {
			pool.shutdownNow();
		}
	}

}
