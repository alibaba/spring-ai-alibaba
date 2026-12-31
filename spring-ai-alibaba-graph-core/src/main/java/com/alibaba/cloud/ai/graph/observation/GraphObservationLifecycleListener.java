/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.alibaba.cloud.ai.graph.observation;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.observation.metric.SpringAiAlibabaObservationMetricAttributes;
import com.alibaba.cloud.ai.graph.observation.node.GraphNodeObservationContext;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Graph Lifecycle Listener for Observability
 *
 * This listener integrates with Micrometer Observation API to provide
 * distributed tracing
 * for StateGraph execution. It tracks individual node executions linked to a
 * parent
 * Graph Observation.
 *
 * It captures state changes as input and output for each node, and records
 * standardized
 * metric attributes.
 *
 * @author sixiyida
 */
public class GraphObservationLifecycleListener implements GraphLifecycleListener {

	private static final Logger log = LoggerFactory.getLogger(GraphObservationLifecycleListener.class);

	private static final Map<String, GraphObservationContext> CONTEXTS = new ConcurrentHashMap<>();

	/**
	 * How many finished executions may stay readable while a node notification is still in
	 * flight. A late notification arrives within the same step, so a small window is
	 * enough, and a callback that never arrives cannot pin contexts forever.
	 */
	private static final int MAX_FINISHED_EXECUTIONS = 32;

	private static final Deque<GraphObservationContext> FINISHED_EXECUTIONS = new ConcurrentLinkedDeque<>();

	private final ObservationRegistry observationRegistry;

	public GraphObservationLifecycleListener(ObservationRegistry observationRegistry) {
		this.observationRegistry = observationRegistry;
	}

	public static class GraphObservationContext {
		final String executionId;
		final Observation graphObservation;
		final Map<String, Observation> nodeObservations = new ConcurrentHashMap<>();
		final Map<String, Observation.Scope> nodeScopes = new ConcurrentHashMap<>();
		final AtomicBoolean graphFinished = new AtomicBoolean(false);

		public GraphObservationContext(String executionId, Observation graphObservation) {
			this.executionId = executionId;
			this.graphObservation = graphObservation;
		}
	}

	public static void register(String executionId, Observation graphObservation) {
		if (executionId != null && graphObservation != null) {
			CONTEXTS.put(executionId, new GraphObservationContext(executionId, graphObservation));
		}
	}

	/**
	 * Marks an execution as finished. Its context is dropped only once the node
	 * notifications that are still in flight have run, because the last word about a node
	 * can arrive after the graph ended: a parallel aggregation may pick a sibling while a
	 * failed branch is still being reported.
	 * @param executionId the id of the execution that ended
	 */
	public static void unregister(String executionId) {
		if (executionId == null) {
			return;
		}
		GraphObservationContext ctx = CONTEXTS.get(executionId);
		if (ctx == null) {
			return;
		}
		ctx.graphFinished.set(true);
		if (releaseIfDrained(executionId, ctx)) {
			return;
		}
		// A node notification is still in flight, typically a branch whose sibling the
		// aggregation picked first. Keep the execution readable for it, but bound how many
		// finished executions wait that way: a notification that never arrives, such as one
		// addressed to a stream child id instead of the node that opened the observation,
		// must not pin the context and the graph state it holds forever.
		if (!FINISHED_EXECUTIONS.contains(ctx)) {
			FINISHED_EXECUTIONS.addLast(ctx);
		}
		while (FINISHED_EXECUTIONS.size() > MAX_FINISHED_EXECUTIONS) {
			GraphObservationContext evicted = FINISHED_EXECUTIONS.pollFirst();
			if (evicted == null) {
				break;
			}
			// Remove by identity: a newer execution may have reused the same id and
			// replaced the context, and evicting the stale entry must not drop the active
			// one. The callbacks still to come look the execution up by id, so they will
			// not find an evicted context. Close its scopes here, otherwise the thread that
			// opened them keeps the observation and the graph state it holds.
			CONTEXTS.remove(evicted.executionId, evicted);
			closeScopes(evicted);
		}
	}

	private static boolean releaseIfDrained(String executionId, GraphObservationContext ctx) {
		if (!ctx.graphFinished.get() || !ctx.nodeObservations.isEmpty()) {
			return false;
		}
		if (!CONTEXTS.remove(executionId, ctx)) {
			return false;
		}
		FINISHED_EXECUTIONS.remove(ctx);
		closeScopes(ctx);
		return true;
	}

	private static void closeScopes(GraphObservationContext ctx) {
		for (Observation.Scope scope : ctx.nodeScopes.values()) {
			try {
				scope.close();
			} catch (Exception e) {
				log.warn("Failed to close scope during unregister", e);
			}
		}
		ctx.nodeScopes.clear();
	}

	/**
	 * Number of executions the listener still keeps. Visible for testing.
	 * @return how many execution contexts are registered
	 */
	static int trackedExecutions() {
		return CONTEXTS.size();
	}

	private static void releaseIfDrained(Map<String, Object> state, GraphObservationContext ctx) {
		String executionId = executionId(state);
		if (executionId != null) {
			releaseIfDrained(executionId, ctx);
		}
	}

	@Override
	public void onStart(String nodeId, Map<String, Object> state, RunnableConfig config) {
		if (com.alibaba.cloud.ai.graph.StateGraph.START.equals(nodeId)) {
			startGraphObservation(state);
		}
	}

	@Override
	public void onComplete(String nodeId, Map<String, Object> state, RunnableConfig config) {
		if (com.alibaba.cloud.ai.graph.StateGraph.END.equals(nodeId)) {
			stopGraphObservation(state, true, null);
		}
	}

	@Override
	public void onNodeError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
		// A parallel branch failed while the aggregation still lets the graph continue, so
		// only the node observation is closed here; handleError removes it from the maps.
		handleError(nodeId, state, ex, config);
	}

	@Override
	public void onNodeCancelled(String nodeId, Map<String, Object> state, RunnableConfig config) {
		cancelNodeObservation(nodeId, state, config);
	}

	@Override
	public void onError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
		log.error("Error in graph/node {}: {}", nodeId, ex.getMessage());
		// Handle Node Error
		handleError(nodeId, state, ex, config);
		// Handle Graph Error (Stop Graph Obs if needed, or if bubbling)
		// Usually onError is called for the node that failed.
		// If we want to fail the GRAPH too, we should do it.
		// But GraphRunner continues? No, GraphRunner returns Flux.error usually.
		stopGraphObservation(state, false, ex);
	}

	@Override
	public void before(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
		startNodeObservation(nodeId, state, config);
	}

	@Override
	public void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
		stopNodeObservation(nodeId, state, config);
	}

	private void startGraphObservation(Map<String, Object> state) {
		String executionId = (String) state.get(GraphLifecycleListener.EXECUTION_ID_KEY);
		if (executionId == null) {
			return;
		}

		// Start Graph Observation. The graph context is supplied so that the typed
		// observation handlers (GraphObservationHandler and friends) receive it; without a
		// context of the expected type their supportsContext check fails and no metric is
		// ever recorded. The fully qualified name is required because this listener has an
		// inner class with the same simple name.
		Observation graphObs = Observation.createNotStarted("spring.ai.alibaba.graph.graph-execution",
				() -> new com.alibaba.cloud.ai.graph.observation.graph.GraphObservationContext("graph-execution",
						state, null),
				observationRegistry);

		// Set Standard Metric Attributes
		graphObs.lowCardinalityKeyValue(
				SpringAiAlibabaObservationMetricAttributes.GRAPH_NAME.value(),
				"graph-execution");

		// Set Input attributes
		String input = dumpState(state);
		graphObs.highCardinalityKeyValue(
				SpringAiAlibabaObservationMetricAttributes.LANGFUSE_INPUT.value(),
				input);
		graphObs.highCardinalityKeyValue(
				SpringAiAlibabaObservationMetricAttributes.GEN_AI_PROMPT.value(),
				input);

		graphObs.start();

		// Register valid observation context
		register(executionId, graphObs);
	}

	private void stopGraphObservation(Map<String, Object> state, boolean success, Throwable ex) {
		String executionId = (String) state.get(GraphLifecycleListener.EXECUTION_ID_KEY);
		if (executionId == null) {
			return;
		}

		GraphObservationContext ctx = CONTEXTS.get(executionId);
		if (ctx == null || ctx.graphObservation == null) {
			return;
		}

		Observation obs = ctx.graphObservation;

		if (success) {
			obs.lowCardinalityKeyValue(
					SpringAiAlibabaObservationMetricAttributes.GRAPH_SUCCESS.value(),
					"true");

			String output = dumpState(state);
			obs.highCardinalityKeyValue(
					SpringAiAlibabaObservationMetricAttributes.LANGFUSE_OUTPUT.value(),
					output);
			obs.highCardinalityKeyValue(
					SpringAiAlibabaObservationMetricAttributes.GEN_AI_COMPLETION.value(),
					output);
		} else {
			obs.lowCardinalityKeyValue(
					SpringAiAlibabaObservationMetricAttributes.GRAPH_SUCCESS.value(),
					"false");
			if (ex != null) {
				obs.error(ex);
			}
			// The graph failed, so a node observation that is still open never got its own
			// terminal scene. That is the case for a node whose stream fails under a child
			// id: the error is reported for the child, the owner stays open, and its later
			// after() would record a success for a node that failed. Close it with the error
			// here instead.
			failOpenNodeObservations(ctx, ex);
		}

		obs.stop();
		// Unregister context
		unregister(executionId);
	}

	private static void failOpenNodeObservations(GraphObservationContext ctx, Throwable ex) {
		for (String key : List.copyOf(ctx.nodeObservations.keySet())) {
			Observation.Scope scope = ctx.nodeScopes.remove(key);
			if (scope != null) {
				scope.close();
			}
			Observation nodeObservation = ctx.nodeObservations.remove(key);
			if (nodeObservation == null) {
				continue;
			}
			nodeObservation.lowCardinalityKeyValue(
					SpringAiAlibabaObservationMetricAttributes.GRAPH_NODE_SUCCESS.value(),
					"false");
			if (ex != null) {
				nodeObservation.error(ex);
			}
			nodeObservation.stop();
		}
	}

	private void startNodeObservation(String nodeId, Map<String, Object> state, RunnableConfig config) {
		GraphObservationContext ctx = getContext(state);
		if (ctx == null) {
			// Log at debug level to avoid spam if context is not expected always
			log.debug("No observation context found for node execution {}", nodeId);
			return;
		}

		// Supply the node context so that GraphNodeObservationHandler is notified; see the
		// note in startGraphObservation for why a typed context is mandatory.
		Observation nodeObservation = Observation.createNotStarted("spring.ai.alibaba.graph.node." + nodeId,
				() -> new GraphNodeObservationContext(nodeId, "execute"),
				observationRegistry)
			.parentObservation(ctx.graphObservation);

		// Record Standard Metric Attributes
		nodeObservation.lowCardinalityKeyValue(
				SpringAiAlibabaObservationMetricAttributes.GRAPH_NODE_NAME.value(),
				nodeId);

		// Set node input attributes (Dump valid state as High Cardinality)
		String nodeInput = dumpState(state);
		nodeObservation.highCardinalityKeyValue(SpringAiAlibabaObservationMetricAttributes.LANGFUSE_INPUT.value(),
				nodeInput);
		nodeObservation.highCardinalityKeyValue(SpringAiAlibabaObservationMetricAttributes.GEN_AI_PROMPT.value(),
				nodeInput);

		nodeObservation.start();
		// Open scope to propagate context
		Observation.Scope scope = nodeObservation.openScope();

		String key = observationKey(nodeId, config);
		ctx.nodeObservations.put(key, nodeObservation);
		ctx.nodeScopes.put(key, scope);
	}

	private void cancelNodeObservation(String nodeId, Map<String, Object> state, RunnableConfig config) {
		GraphObservationContext ctx = getContext(state);
		if (ctx == null)
			return;

		String key = observationKey(nodeId, config);
		Observation.Scope scope = ctx.nodeScopes.remove(key);
		if (scope != null) {
			scope.close();
		}

		Observation nodeObservation = ctx.nodeObservations.remove(key);
		if (nodeObservation != null) {
			// A cancelled branch neither completed nor failed, so the observation is
			// stopped without an outcome and the handler skips the meters.
			if (nodeObservation.getContext() instanceof GraphNodeObservationContext nodeContext) {
				nodeContext.markCancelled();
			}
			nodeObservation.stop();
			log.debug("Node {} observation cancelled", nodeId);
		}
		releaseIfDrained(state, ctx);
	}

	private void stopNodeObservation(String nodeId, Map<String, Object> state, RunnableConfig config) {
		GraphObservationContext ctx = getContext(state);
		if (ctx == null)
			return;

		String key = observationKey(nodeId, config);
		Observation.Scope scope = ctx.nodeScopes.remove(key);
		if (scope != null) {
			scope.close();
		}

		Observation nodeObservation = ctx.nodeObservations.remove(key);
		if (nodeObservation != null) {
			// Record Success Status
			nodeObservation.lowCardinalityKeyValue(
					SpringAiAlibabaObservationMetricAttributes.GRAPH_NODE_SUCCESS.value(),
					"true");

			// Set node output attributes (Dump valid state)
			String nodeOutput = dumpState(state);
			nodeObservation.highCardinalityKeyValue(SpringAiAlibabaObservationMetricAttributes.LANGFUSE_OUTPUT.value(),
					nodeOutput);
			nodeObservation.highCardinalityKeyValue(
					SpringAiAlibabaObservationMetricAttributes.GEN_AI_COMPLETION.value(), nodeOutput);

			nodeObservation.stop();
			log.debug("Node {} observation stopped", nodeId);
		}
		releaseIfDrained(state, ctx);
	}

	private void handleError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
		GraphObservationContext ctx = getContext(state);
		if (ctx != null) {
			String key = observationKey(nodeId, config);
			Observation.Scope scope = ctx.nodeScopes.remove(key);
			if (scope != null) {
				scope.close();
			}

			Observation nodeObservation = ctx.nodeObservations.remove(key);
			if (nodeObservation != null) {
				// Record Failure Status
				nodeObservation.lowCardinalityKeyValue(
						SpringAiAlibabaObservationMetricAttributes.GRAPH_NODE_SUCCESS.value(),
						"false");

				nodeObservation.error(ex);
				nodeObservation.stop();
			}
			releaseIfDrained(state, ctx);
		}
	}

	/**
	 * Two dispatches of the same node can run in parallel, for example when a
	 * {@code MultiCommand} sends two inputs to one worker, so observations are kept per
	 * invocation. The node id stays the metric tag; the task id only identifies the map
	 * entry.
	 * @param nodeId the node the observation belongs to
	 * @param config the config of the invocation, may be null
	 * @return the key the observation is stored under
	 */
	private static String observationKey(String nodeId, RunnableConfig config) {
		return config == null ? nodeId : config.taskId().orElse(nodeId);
	}

	private static String executionId(Map<String, Object> state) {
		if (state == null) {
			return null;
		}
		Object id = state.get(GraphLifecycleListener.EXECUTION_ID_KEY);
		return id instanceof String executionId ? executionId : null;
	}

	private GraphObservationContext getContext(Map<String, Object> state) {
		String executionId = executionId(state);
		return executionId == null ? null : CONTEXTS.get(executionId);
	}

	private String dumpState(Map<String, Object> state) {
		if (state == null || state.isEmpty()) {
			return "empty state";
		}
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, Object> entry : state.entrySet()) {
			String key = entry.getKey();
			// Skip internal keys and large logs
			if (key.startsWith("_") || "logs".equals(key)) {
				continue;
			}
			Object value = entry.getValue();
			String valStr = String.valueOf(value);
			if (valStr.length() > 1000) {
				valStr = valStr.substring(0, 1000) + "... (truncated)";
			}
			sb.append(key).append("=").append(valStr).append("; ");
		}
		return sb.length() > 0 ? sb.toString() : "empty visible state";
	}
}
