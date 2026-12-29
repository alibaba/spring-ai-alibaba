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

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Default implementation of TaskRepository using a thread pool for background execution.
 *
 * @author Spring AI Alibaba
 */
public class DefaultTaskRepository implements TaskRepository {

	private final Map<String, BackgroundTask> backgroundTasks = new ConcurrentHashMap<>();

	private final ExecutorService executor;

	private final boolean ownsExecutor;

	/**
	 * Use a bounded pool for background work. If the queue fills up, submission
	 * fails without displacing an existing task or blocking the caller.
	 */
	public DefaultTaskRepository() {
		this(createDefaultExecutor(), true);
	}

	static ThreadPoolExecutor createDefaultExecutor() {
		int threads = Math.min(200, Runtime.getRuntime().availableProcessors() * 4);
		ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 60L, TimeUnit.SECONDS,
				new LinkedBlockingQueue<>(1000), r -> {
					Thread thread = new Thread(r);
					thread.setDaemon(true);
					thread.setName("background-task-" + thread.getId());
					return thread;
				});
		pool.allowCoreThreadTimeOut(true);
		return pool;
	}

	/**
	 * Create a repository with a custom executor service.
	 */
	public DefaultTaskRepository(ExecutorService executor) {
		this(executor, false);
	}

	/**
	 * Internal constructor for specifying executor ownership.
	 */
	public DefaultTaskRepository(ExecutorService executor, boolean ownsExecutor) {
		this.executor = executor;
		this.ownsExecutor = ownsExecutor;
	}

	@Override
	public BackgroundTask getTask(String taskId) {
		return this.backgroundTasks.get(taskId);
	}

	@Override
	public BackgroundTask putTask(String taskId, Supplier<String> taskExecution) {
		Objects.requireNonNull(taskId, "taskId");
		Objects.requireNonNull(taskExecution, "taskExecution");
		CompletableFuture<String> future = new CompletableFuture<>();
		// CompletableFuture cancellation alone cannot interrupt a running supplier.
		FutureTask<Void> worker = new FutureTask<>(() -> {
			try {
				future.complete(taskExecution.get());
			}
			catch (Throwable ex) {
				future.completeExceptionally(ex);
			}
		}, null);
		ExecutorService taskExecutor = this.executor;
		BackgroundTask backgroundTask = new BackgroundTask(taskId, future) {

			@Override
			public boolean cancel(boolean mayInterruptIfRunning) {
				if (!super.cancel(mayInterruptIfRunning)) {
					return false;
				}
				worker.cancel(mayInterruptIfRunning);
				if (taskExecutor instanceof ThreadPoolExecutor pool) {
					pool.remove(worker);
				}
				return true;
			}

		};
		taskExecutor.execute(worker);
		BackgroundTask previous = this.backgroundTasks.put(taskId, backgroundTask);
		cancelIfRunning(previous);
		return backgroundTask;
	}

	@Override
	public void removeTask(String taskId) {
		cancelIfRunning(this.backgroundTasks.remove(taskId));
	}

	@Override
	public void clear() {
		this.backgroundTasks.forEach((id, task) -> {
			if (this.backgroundTasks.remove(id, task)) {
				cancelIfRunning(task);
			}
		});
	}

	/**
	 * Remove completed tasks from the repository.
	 */
	public void clearCompletedTasks() {
		this.backgroundTasks.entrySet().removeIf(entry -> entry.getValue().isCompleted());
	}

	private static void cancelIfRunning(BackgroundTask task) {
		if (task != null && !task.isCompleted()) {
			task.cancel(true);
		}
	}

	/**
	 * Shutdown the executor service if this repository owns it.
	 */
	public void shutdown() {
		if (this.ownsExecutor && this.executor != null) {
			this.executor.shutdown();
			try {
				if (!this.executor.awaitTermination(60, TimeUnit.SECONDS)) {
					this.executor.shutdownNow();
				}
			}
			catch (InterruptedException e) {
				this.executor.shutdownNow();
				Thread.currentThread().interrupt();
			}
		}
	}

}
