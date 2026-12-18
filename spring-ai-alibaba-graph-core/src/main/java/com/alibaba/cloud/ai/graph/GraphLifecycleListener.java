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
package com.alibaba.cloud.ai.graph;

import java.util.Map;

/**
 * Interface for listening to graph lifecycle events, allowing callbacks to be
 * triggered
 * at key points during graph execution. Classes implementing this interface can
 * listen
 * for and respond to events such as node start, error occurrence, and node
 * completion
 * within the graph.
 *
 * @author disaster
 * @version 1.0.0
 */
public interface GraphLifecycleListener {

	String EXECUTION_ID_KEY = "_graph_execution_id_";

	/**
	 * Callback triggered when a node in the graph starts execution.
	 * 
	 * @param nodeId The unique identifier of the node.
	 * @param state  The current state of the graph at the start of the node
	 *               execution.
	 */
	default void onStart(String nodeId, Map<String, Object> state, RunnableConfig config) {
	}

	/**
	 * Callback triggered before a node in the graph starts execution.
	 * 
	 * @param nodeId  The unique identifier of the node.
	 * @param state   The current state of the graph before the node execution.
	 * @param config  The configuration associated with the runnable task.
	 * @param curTime The timestamp when this callback is triggered.
	 */
	default void before(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
	}

	/**
	 * Callback triggered after a node in the graph completes execution.
	 * 
	 * @param nodeId  The unique identifier of the node.
	 * @param state   The current state of the graph after the node execution.
	 * @param config  The configuration associated with the runnable task.
	 * @param curTime The timestamp when this callback is triggered.
	 */
	default void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
	}

	/**
	 * Callback triggered when an error occurs during the execution of a graph node.
	 * 
	 * @param nodeId The unique identifier of the node where the error occurred.
	 * @param state  The state of the graph at the time of the error.
	 * @param ex     The exception that was thrown during node execution.
	 */
	default void onError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
	}

	/**
	 * Callback triggered when a single node fails. This is not the same as
	 * {@link #onError}: a node can fail while the graph keeps running, for example when
	 * one branch of an {@code ANY_OF} parallel step is absorbed by the aggregation.
	 * 
	 * @param nodeId The unique identifier of the failed node.
	 * @param state  The state of the graph at the time of the failure.
	 * @param ex     The exception thrown by the node.
	 * @param config The configuration associated with the runnable task.
	 */
	default void onNodeError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
	}

	/**
	 * Callback triggered when a single node is cancelled. A parallel branch is cancelled
	 * when the aggregation already picked another branch, so the node neither completed
	 * nor failed and must not be accounted for as either.
	 * @param nodeId The unique identifier of the cancelled node.
	 * @param state  The state of the graph at the time of the cancellation.
	 * @param config The configuration associated with the runnable task.
	 */
	default void onNodeCancelled(String nodeId, Map<String, Object> state, RunnableConfig config) {
	}

	/**
	 * Callback triggered when a node completes its execution successfully.
	 * 
	 * @param nodeId The unique identifier of the completed node.
	 * @param state  The final state of the graph after node completion.
	 */
	default void onComplete(String nodeId, Map<String, Object> state, RunnableConfig config) {
	}

	/** Receives task attempts with identities that distinguish repeated dispatches. */
	default void onTaskAttempt(TaskAttemptEvent event, RunnableConfig config) {
	}

}
