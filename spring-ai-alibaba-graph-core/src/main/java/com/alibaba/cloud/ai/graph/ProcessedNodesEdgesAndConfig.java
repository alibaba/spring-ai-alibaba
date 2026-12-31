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

import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.internal.edge.Edge;
import com.alibaba.cloud.ai.graph.internal.edge.EdgeValue;
import com.alibaba.cloud.ai.graph.internal.node.Node;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static java.lang.String.format;
import static java.util.concurrent.CompletableFuture.completedFuture;

/**
 * The type Processed nodes edges and config.
 */
public record ProcessedNodesEdgesAndConfig(StateGraph.Nodes nodes, StateGraph.Edges edges, Set<String> interruptsBefore,
		Set<String> interruptsAfter, Map<String, KeyStrategy> keyStrategyMap, List<KeyStrategyRule> keyStrategyRules,
		Map<String, String> parallelJoins, Map<String, List<String>> inlineGraphPaths) {

	public ProcessedNodesEdgesAndConfig(StateGraph.Nodes nodes, StateGraph.Edges edges, Set<String> interruptsBefore,
			Set<String> interruptsAfter, Map<String, KeyStrategy> keyStrategyMap, List<KeyStrategyRule> keyStrategyRules,
			Map<String, String> parallelJoins) {
		this(nodes, edges, interruptsBefore, interruptsAfter, keyStrategyMap, keyStrategyRules, parallelJoins, Map.of());
	}

	public ProcessedNodesEdgesAndConfig(StateGraph.Nodes nodes, StateGraph.Edges edges, Set<String> interruptsBefore,
			Set<String> interruptsAfter, Map<String, KeyStrategy> keyStrategyMap, Map<String, String> parallelJoins) {
		this(nodes, edges, interruptsBefore, interruptsAfter, keyStrategyMap, KeyStrategyRule.NONE, parallelJoins,
				Map.of());
	}

	/**
	 * Builds the processed data without any rule. The rules of the sub graphs are
	 * collected by {@link #process(StateGraph, CompileConfig)}, so a caller that builds
	 * the record by hand has no rule to pass on.
	 * @param nodes the nodes
	 * @param edges the edges
	 * @param interruptsBefore the nodes that interrupt before they run
	 * @param interruptsAfter the nodes that interrupt after they run
	 * @param keyStrategyMap the strategies of the exact state keys
	 * @param parallelJoins the parallel joins
	 * @param inlineGraphPaths the inline graph paths
	 */
	public ProcessedNodesEdgesAndConfig(StateGraph.Nodes nodes, StateGraph.Edges edges, Set<String> interruptsBefore,
			Set<String> interruptsAfter, Map<String, KeyStrategy> keyStrategyMap, Map<String, String> parallelJoins,
			Map<String, List<String>> inlineGraphPaths) {
		this(nodes, edges, interruptsBefore, interruptsAfter, keyStrategyMap, KeyStrategyRule.NONE, parallelJoins,
				inlineGraphPaths);
	}

	public ProcessedNodesEdgesAndConfig(StateGraph.Nodes nodes, StateGraph.Edges edges, Set<String> interruptsBefore,
			Set<String> interruptsAfter, Map<String, KeyStrategy> keyStrategyMap) {
		this(nodes, edges, interruptsBefore, interruptsAfter, keyStrategyMap, Map.of());
	}

	/**
	 * Process processed nodes edges and config.
	 * 
	 * @param stateGraph the state graph
	 * @param config     the config
	 * @return the processed nodes edges and config
	 * @throws GraphStateException the graph state exception
	 */
	static ProcessedNodesEdgesAndConfig process(StateGraph stateGraph, CompileConfig config)
			throws GraphStateException {

		var subgraphNodes = stateGraph.nodes.onlySubStateGraphNodes();
		Map<String, KeyStrategy> keyStrategyMap = new LinkedHashMap<>();
		List<KeyStrategyRule> keyStrategyRules = new ArrayList<>();
		for (var node : stateGraph.nodes.elements) {
			if (node instanceof SubGraphNode subGraphNode) {
				mergeStrategies(keyStrategyMap, keyStrategyRules, subGraphNode.keyStrategies(),
						subGraphNode.keyStrategyRules());
			}
		}

		if (subgraphNodes.isEmpty()) {
			return new ProcessedNodesEdgesAndConfig(stateGraph.nodes, stateGraph.edges, config.interruptsBefore(),
					config.interruptsAfter(), keyStrategyMap, List.copyOf(keyStrategyRules),
					Map.copyOf(stateGraph.parallelJoins));
		}

		var interruptsBefore = config.interruptsBefore();
		var interruptsAfter = config.interruptsAfter();
		var nodes = new StateGraph.Nodes(stateGraph.nodes.exceptSubStateGraphNodes());
		var edges = new StateGraph.Edges(stateGraph.edges.elements);

		var parallelJoins = new LinkedHashMap<>(stateGraph.parallelJoins);
		var inlinePaths = new LinkedHashMap<String, List<String>>();

		// Collect descendants separately. Rules are resolved from last to first,
		// so an enclosing graph must come after all its inline descendants.
		List<KeyStrategyRule> descendantRules = new ArrayList<>();
		for (var subgraphNode : subgraphNodes) {

			var sgWorkflow = subgraphNode.subGraph();

			ProcessedNodesEdgesAndConfig processedSubGraph = process(sgWorkflow, config);
			mergeStrategies(keyStrategyMap, descendantRules, processedSubGraph.keyStrategyMap(),
					processedSubGraph.keyStrategyRules());

			StateGraph.Nodes processedSubGraphNodes = processedSubGraph.nodes;
			StateGraph.Edges processedSubGraphEdges = processedSubGraph.edges;

			//
			// Process START Node
			//
			var sgEdgeStart = processedSubGraphEdges.edgeBySourceId(START).orElseThrow();

			if (sgEdgeStart.isParallel()) {
				throw new GraphStateException("subgraph not support start with parallel branches yet!");
			}

			var sgEdgeStartTarget = sgEdgeStart.target();

			if (sgEdgeStartTarget.id() == null) {
				throw new GraphStateException(format("the target for node '%s' is null!", subgraphNode.id()));
			}

			var sgEdgeStartRealTargetId = subgraphNode.formatId(sgEdgeStartTarget.id());
			parallelJoins.replaceAll((fork, join) -> Objects.equals(join, subgraphNode.id()) ? sgEdgeStartRealTargetId : join);

			// Process Interruption (Before) Subgraph(s)
			interruptsBefore = interruptsBefore.stream()
					.map(interrupt -> Objects.equals(subgraphNode.id(), interrupt) ? sgEdgeStartRealTargetId
							: interrupt)
					.collect(Collectors.toUnmodifiableSet());

			var edgesWithSubgraphTargetId = edges.edgesByTargetId(subgraphNode.id());

			if (edgesWithSubgraphTargetId.isEmpty()) {
				throw new GraphStateException(
						format("the node '%s' is not present as target in graph!", subgraphNode.id()));
			}

			for (var edgeWithSubgraphTargetId : edgesWithSubgraphTargetId) {

				var newEdge = edgeWithSubgraphTargetId.withSourceAndTargetIdsUpdated(subgraphNode, Function.identity(),
						id -> new EdgeValue((Objects.equals(id, subgraphNode.id())
								? subgraphNode.formatId(sgEdgeStartTarget.id())
								: id)));
				edges.elements.remove(edgeWithSubgraphTargetId);
				edges.elements.add(newEdge);
			}
			//
			// Process END Nodes
			//
			var sgEdgesEnd = processedSubGraphEdges.edgesByTargetId(END);

			var edgeWithSubgraphSourceId = edges.edgeBySourceId(subgraphNode.id()).orElseThrow();

			if (edgeWithSubgraphSourceId.isParallel()) {
				throw new GraphStateException("subgraph not support routes to parallel branches yet!");
			}
			for (var join : processedSubGraph.parallelJoins().entrySet()) {
				String joinTarget = END.equals(join.getValue()) ? edgeWithSubgraphSourceId.target().id()
						: subgraphNode.formatId(join.getValue());
				if (joinTarget == null) {
					throw new GraphStateException("An inline subgraph that joins at END requires a direct exit edge");
				}
				parallelJoins.put(subgraphNode.formatId(join.getKey()), joinTarget);
			}

			// Process Interruption (After) Subgraph(s)
			if (interruptsAfter.contains(subgraphNode.id())) {

				var exceptionMessage = (edgeWithSubgraphSourceId.target()
						.id() == null) ? "'interruption after' on subgraph is not supported yet!"
								: format(
										"'interruption after' on subgraph is not supported yet! consider to use 'interruption before' node: '%s'",
										edgeWithSubgraphSourceId.target().id());
				throw new GraphStateException(exceptionMessage);
			}

			var exitTarget = edgeWithSubgraphSourceId.target();
			Function<String, EdgeValue> endTarget = id -> (Objects.equals(id, END) ? exitTarget
					: new EdgeValue(subgraphNode.formatId(id)));
			// A conditional route to END inside the subgraph can only name a node, so when
			// the subgraph's own exit is conditional too, that route goes through an exit
			// node that carries the parent's exit edge.
			Function<String, EdgeValue> conditionalEndTarget = endTarget;
			if (exitTarget.id() == null && sgEdgesEnd.stream().anyMatch(ProcessedNodesEdgesAndConfig::isConditional)) {
				var exitId = subgraphNode.formatId(END);
				if (nodes.anyMatchById(exitId) || stateGraph.nodes.anyMatchById(exitId)) {
					throw new GraphStateException(format(
							"node '%s' has the id of the exit node of inline subgraph '%s', rename it", exitId,
							subgraphNode.id()));
				}
				nodes.elements.add(new Node(exitId, compileConfig -> (state, runnableConfig) -> completedFuture(Map.of())));
				edges.elements.add(new Edge(exitId, exitTarget));
				inlinePaths.put(exitId, List.of(subgraphNode.id()));
				conditionalEndTarget = id -> new EdgeValue(Objects.equals(id, END) ? exitId : subgraphNode.formatId(id));
			}
			for (var sgEdgeEnd : sgEdgesEnd) {
				edges.elements.add(sgEdgeEnd.withSourceAndTargetIdsUpdated(subgraphNode, subgraphNode::formatId,
						isConditional(sgEdgeEnd) ? conditionalEndTarget : endTarget));
			}
			edges.elements.remove(edgeWithSubgraphSourceId);

			//
			// Process edges
			//
			processedSubGraphEdges.elements.stream()
					.filter(e -> !Objects.equals(e.sourceId(), START))
					.filter(e -> !e.anyMatchByTargetId(END))
					.map(e -> e.withSourceAndTargetIdsUpdated(subgraphNode, subgraphNode::formatId,
							id -> new EdgeValue(subgraphNode.formatId(id))))
					.forEach(edges.elements::add);

			//
			// Process nodes
			//
			for (var node : processedSubGraphNodes.elements) {
				var path = new ArrayList<String>();
				path.add(subgraphNode.id());
				path.addAll(processedSubGraph.inlineGraphPaths().getOrDefault(node.id(), List.of()));
				inlinePaths.put(subgraphNode.formatId(node.id()), List.copyOf(path));
				nodes.elements.add(node.withIdUpdated(subgraphNode::formatId));
			}
		}

		keyStrategyRules.addAll(0, descendantRules);
		return new ProcessedNodesEdgesAndConfig(nodes, edges, interruptsBefore, interruptsAfter, keyStrategyMap,
				List.copyOf(keyStrategyRules), Map.copyOf(parallelJoins), Map.copyOf(inlinePaths));
	}

	private static boolean isConditional(Edge edge) {
		return edge.targets().stream().anyMatch(target -> target.id() == null);
	}

	/**
	 * Merges the strategies of a subgraph into the strategies of the parent graph.
	 * <p>
	 * A strategy registered for a key is only taken over when the parent graph does not
	 * register one for that key itself. The rules of the subgraph are appended to the
	 * rules of the parent graph, so that the rules of several subgraphs all keep
	 * applying instead of one of them replacing the others.
	 * </p>
	 * @param target the strategies of the parent graph
	 * @param targetRules the rules of the parent graph
	 * @param source the strategies of the subgraph
	 * @param sourceRules the rules of the subgraph
	 */
	private static void mergeStrategies(Map<String, KeyStrategy> target, List<KeyStrategyRule> targetRules,
			Map<String, KeyStrategy> source, List<KeyStrategyRule> sourceRules) {
		for (var entry : source.entrySet()) {
			target.merge(entry.getKey(), entry.getValue(), (existing, incoming) ->
					existing == KeyStrategyResolver.UNTRACKED_FALLBACK ? incoming : existing);
		}
		if (sourceRules != null) {
			targetRules.addAll(sourceRules);
		}
	}
}
