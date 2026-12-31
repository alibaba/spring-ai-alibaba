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

import com.alibaba.cloud.ai.graph.action.AsyncCommandAction;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.AsyncMultiCommandAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.exception.Errors;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.internal.edge.Edge;
import com.alibaba.cloud.ai.graph.internal.edge.EdgeCondition;
import com.alibaba.cloud.ai.graph.internal.edge.EdgeValue;
import com.alibaba.cloud.ai.graph.internal.node.Node;
import com.alibaba.cloud.ai.graph.internal.node.SubCompiledGraphNode;
import com.alibaba.cloud.ai.graph.internal.node.SubStateGraphNode;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.alibaba.cloud.ai.graph.serializer.plain_text.PlainTextStateSerializer;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.alibaba.cloud.ai.graph.serializer.std.SpringAIStateSerializer;
import com.alibaba.cloud.ai.graph.state.AgentStateFactory;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static java.util.concurrent.CompletableFuture.completedFuture;

/**
 * Represents a state graph with nodes and edges.
 */
public class StateGraph {

	/**
	 * Constant representing the END of the graph.
	 */
	public static final String END = "__END__";

	/**
	 * Constant representing the START of the graph.
	 */
	public static final String START = "__START__";

	/**
	 * Constant representing the ERROR of the graph.
	 */
	public static final String ERROR = "__ERROR__";

	/**
	 * Constant representing the NODE_BEFORE of the graph.
	 */
	public static final String NODE_BEFORE = "__NODE_BEFORE__";

	/**
	 * Constant representing the NODE_AFTER of the graph.
	 */
	public static final String NODE_AFTER = "__NODE_AFTER__";

	/**
	 * Constant representing the failure of a single node. Unlike {@link #ERROR} this does
	 * not mean the graph failed: a parallel branch can fail while the aggregation still
	 * lets the graph continue.
	 */
	public static final String NODE_ERROR = "__NODE_ERROR__";

	/**
	 * Constant representing the cancellation of a single node. A parallel branch is
	 * cancelled when the aggregation has already picked another branch, so the node
	 * neither completed nor failed.
	 */
	public static final String NODE_CANCELLED = "__NODE_CANCELLED__";

	/**
	 * Collection of nodes in the graph.
	 */
	final Nodes nodes = new Nodes();

	/**
	 * Collection of edges in the graph.
	 */
	final Edges edges = new Edges();

	final Map<String, String> parallelJoins = new LinkedHashMap<>();

	/**
	 * Factory for providing key strategies.
	 */
	private final KeyStrategyFactory keyStrategyFactory;

	/**
	 * Name of the graph.
	 */
	private final String name;

	/**
	 * Serializer for the state.
	 */
	private final StateSerializer stateSerializer;

	/**
	 * Default Jackson serializer instance.
	 */
	public static final StateSerializer DEFAULT_JACKSON_SERIALIZER = new SpringAIJacksonStateSerializer(OverAllState::new, new ObjectMapper());

	/**
	 * Constructs a StateGraph with the specified name, key strategy factory, and state
	 * serializer.
	 * @param name the name of the graph
	 * @param keyStrategyFactory the factory for providing key strategies
	 * @param stateSerializer the plain text state serializer to use
	 * @deprecated Use {@link #StateGraph(String, KeyStrategyFactory, StateSerializer)} instead
	 */
	@Deprecated
	public StateGraph(String name, KeyStrategyFactory keyStrategyFactory, PlainTextStateSerializer stateSerializer) {
		this(name, keyStrategyFactory, (StateSerializer) stateSerializer);
	}

	/**
	 * Constructs a StateGraph with the specified key strategy factory and plain text state serializer.
	 * @param keyStrategyFactory the factory for providing key strategies
	 * @param stateSerializer the plain text state serializer to use
	 * @deprecated Use {@link #StateGraph(KeyStrategyFactory, StateSerializer)} instead
	 */
	@Deprecated
	public StateGraph(KeyStrategyFactory keyStrategyFactory, PlainTextStateSerializer stateSerializer) {
		this(keyStrategyFactory, (StateSerializer) stateSerializer);
	}

	/**
	 * Constructs a StateGraph with the specified name, key strategy factory, and SpringAI
	 * state serializer.
	 * @param name the name of the graph
	 * @param keyStrategyFactory the factory for providing key strategies
	 * @param stateSerializer the SpringAI state serializer to use
	 * @deprecated Use {@link #StateGraph(String, KeyStrategyFactory, StateSerializer)} instead
	 */
	@Deprecated
	public StateGraph(String name, KeyStrategyFactory keyStrategyFactory, SpringAIStateSerializer stateSerializer) {
		this(name, keyStrategyFactory, (StateSerializer) stateSerializer);
	}

	/**
	 * Constructs a StateGraph with the specified key strategy factory and SpringAI state
	 * serializer.
	 * @param keyStrategyFactory the factory for providing key strategies
	 * @param stateSerializer the SpringAI state serializer to use
	 * @deprecated Use {@link #StateGraph(KeyStrategyFactory, StateSerializer)} instead
	 */
	@Deprecated
	public StateGraph(KeyStrategyFactory keyStrategyFactory, SpringAIStateSerializer stateSerializer) {
		this(keyStrategyFactory, (StateSerializer) stateSerializer);
	}

	public StateGraph(String name, KeyStrategyFactory keyStrategyFactory) {
		this(name, keyStrategyFactory, DEFAULT_JACKSON_SERIALIZER);
	}
	/**
	 * Constructs a StateGraph with the provided key strategy factory.
	 * @param keyStrategyFactory the factory for providing key strategies
	 */
	public StateGraph(KeyStrategyFactory keyStrategyFactory) {
		this(null, keyStrategyFactory, DEFAULT_JACKSON_SERIALIZER);
	}

	/**
	 * Default constructor that initializes a StateGraph with a Jackson-based state
	 * serializer.
	 */
	public StateGraph() {
		this(null, HashMap::new, DEFAULT_JACKSON_SERIALIZER);
	}

	/**
	 * Constructs a StateGraph with the specified key strategy factory and state serializer.
	 * @param keyStrategyFactory the factory for providing key strategies
	 * @param stateSerializer the state serializer to use
	 */
	public StateGraph(KeyStrategyFactory keyStrategyFactory, StateSerializer stateSerializer) {
		this(null, keyStrategyFactory, Objects.requireNonNull(stateSerializer, "stateSerializer cannot be null"));
	}

	/**
	 * Constructs a StateGraph with the specified name, key strategy factory, and state
	 * serializer.
	 * @param name the name of the graph
	 * @param keyStrategyFactory the factory for providing key strategies
	 * @param stateSerializer the state serializer to use
	 */
	public StateGraph(String name, KeyStrategyFactory keyStrategyFactory, StateSerializer stateSerializer) {
		this.name = name;
		this.keyStrategyFactory = keyStrategyFactory;
		this.stateSerializer = Objects.requireNonNull(stateSerializer, "stateSerializer cannot be null");
	}

	/**
	 * Gets the name of the graph.
	 * @return the name
	 */
	public String getName() {
		return name;
	}

	/**
	 * Gets the state serializer used by this graph.
	 * @return the state serializer
	 */
	public StateSerializer getStateSerializer() {
		return stateSerializer;
	}

	/**
	 * Gets the state factory associated with this graph's state serializer.
	 * @return the state factory
	 */
	public final AgentStateFactory<OverAllState> getStateFactory() {
		return stateSerializer.stateFactory();
	}

	/**
	 * Gets the key strategy factory.
	 * @return the key strategy factory
	 */
	public final KeyStrategyFactory getKeyStrategyFactory() {
		return keyStrategyFactory;
	}

	/**
	 * Adds a node to the graph.
	 * @param id the identifier of the node
	 * @param action the asynchronous node action to be performed by the node
	 * @return this state graph instance
	 * @throws GraphStateException if the node identifier is invalid or the node already
	 * exists
	 */
	public StateGraph addNode(String id, AsyncNodeAction action) throws GraphStateException {
		return addNode(id, AsyncNodeActionWithConfig.of(action));
	}

	/**
	 * Adds a node to the graph with the specified action and configuration.
	 * @param id the identifier of the node
	 * @param actionWithConfig the action to be performed by the node
	 * @return this state graph instance
	 * @throws GraphStateException if the node identifier is invalid or the node already
	 * exists
	 */
	public StateGraph addNode(String id, AsyncNodeActionWithConfig actionWithConfig) throws GraphStateException {
		Node node = new Node(id, (config) -> actionWithConfig);
		return addNode(id, node);
	}

	/**
	 * Adds a node to the graph with the specified identifier and node instance.
	 * @param id the identifier of the node
	 * @param node the node to be added
	 * @return this state graph instance
	 * @throws GraphStateException if the node identifier is invalid or the node already
	 * exists
	 */
	public StateGraph addNode(String id, Node node) throws GraphStateException {
		if (Objects.equals(node.id(), END)) {
			throw Errors.invalidNodeIdentifier.exception(END);
		}
		if (!Objects.equals(node.id(), id)) {
			throw Errors.nodeIdNotMatchError.exception(node.id(), id);
		}

		if (nodes.elements.contains(node)) {
			throw Errors.duplicateNodeError.exception(id);
		}

		nodes.elements.add(node);
		return this;
	}

	/**
	 * Adds node that behave as conditional edges.
	 * @param id the identifier of the node
	 * @param action node action to determine the next target node
	 * @param mappings the mappings of conditions to target nodes
	 * @throws GraphStateException if the node identifier is invalid, the mappings are
	 * empty, or the node already exists
	 */
	public StateGraph addNode(String id, AsyncCommandAction action, Map<String, String> mappings)
			throws GraphStateException {
		// SIMPLER IMPLEMENTATION
		return addNode(id, (state, config) -> completedFuture(Map.of())).addConditionalEdges(id, action, mappings);
	}

	/**
	 * Adds node that behave as parallel conditional edges.
	 * This method allows routing to multiple nodes in parallel based on the multi-command action.
	 * All nodes referenced by the mappings must have outgoing edges to the same
	 * immediate convergence node.
	 * @param id the identifier of the node
	 * @param action multi-command action to determine multiple target nodes for parallel execution
	 * @param mappings the mappings of conditions to target nodes
	 * @return this state graph instance
	 * @throws GraphStateException if the node identifier is invalid, the mappings are
	 * empty, or the node already exists
	 */
	public StateGraph addNode(String id, AsyncMultiCommandAction action, Map<String, String> mappings)
			throws GraphStateException {
		// SIMPLER IMPLEMENTATION
		return addNode(id, (state, config) -> completedFuture(Map.of())).addParallelConditionalEdges(id, action, mappings);
	}

	/**
	 * Adds a subgraph to the state graph by creating a node with the specified
	 * identifier. This implies that the subgraph shares the same state with the parent
	 * graph.
	 * @param id the identifier of the node representing the subgraph
	 * @param subGraph the compiled subgraph to be added
	 * @return this state graph instance
	 * @throws GraphStateException if the node identifier is invalid or the node already
	 * exists
	 */
	public StateGraph addNode(String id, CompiledGraph subGraph) throws GraphStateException {
		return addNode(id, new SubCompiledGraphNode(id, subGraph));
	}

	/**
	 * Adds a compiled subgraph with explicit state keys at its boundary. The child
	 * receives the selected inputs when it starts and restores its own state when
	 * resumed. On completion, the parent applies the child's writes to the selected
	 * output keys using the parent graph's key strategies. An empty set selects no
	 * state keys in that direction.
	 * @param id the identifier of the subgraph node
	 * @param subGraph the compiled subgraph
	 * @param inputKeys keys to copy from the parent state when the subgraph starts
	 * @param outputKeys keys whose updates to apply to the parent state
	 * @return this state graph instance
	 * @throws GraphStateException if the node identifier is invalid or already exists
	 */
	public StateGraph addNode(String id, CompiledGraph subGraph, Set<String> inputKeys, Set<String> outputKeys)
			throws GraphStateException {
		return addNode(id, new SubCompiledGraphNode(id, subGraph, inputKeys, outputKeys));
	}

	/**
	 * Adds a resumable compiled subgraph with custom input and output mapping. The output
	 * mapper is also applied to each committed write, so it must accept partial child
	 * updates. Key strategies for the mapped keys are supplied by the parent graph.
	 */
	public StateGraph addNode(String id, CompiledGraph subGraph, Function<OverAllState, Map<String, Object>> inputs,
			UnaryOperator<Map<String, Object>> outputs) throws GraphStateException {
		return addNode(id, new SubCompiledGraphNode(id, subGraph, inputs, outputs));
	}

	/**
	 * Adds a subgraph to the state graph by creating a node with the specified
	 * identifier. This implies that the subgraph will share the same state with the
	 * parent graph and will be compiled when the parent is compiled.
	 * @param id the identifier of the node representing the subgraph
	 * @param subGraph the subgraph to be added; it will be compiled during compilation of
	 * the parent
	 * @return this state graph instance
	 * @throws GraphStateException if the node identifier is invalid or the node already
	 * exists
	 */
	public StateGraph addNode(String id, StateGraph subGraph) throws GraphStateException {
		if (Objects.equals(id, END)) {
			throw Errors.invalidNodeIdentifier.exception(END);
		}

		subGraph.validateGraph();

		var node = new SubStateGraphNode(id, subGraph);

		if (nodes.elements.contains(node)) {
			throw Errors.duplicateNodeError.exception(id);
		}

		nodes.elements.add(node);
		return this;
	}

	/**
	 * Adds an edge to the graph between the specified source and target nodes.
	 * @param sourceId the identifier of the source node
	 * @param targetId the identifier of the target node
	 * @return this state graph instance
	 * @throws GraphStateException if the edge identifier is invalid or the edge already
	 * exists
	 */
	public StateGraph addEdge(String sourceId, String targetId) throws GraphStateException {
		if (Objects.equals(sourceId, END)) {
			throw Errors.invalidEdgeIdentifier.exception(END);
		}

		var newEdge = new Edge(sourceId, new EdgeValue(targetId));

		int index = edges.elements.indexOf(newEdge);
		if (index >= 0) {
			var existingTargets = edges.elements.get(index).targets();
			if (existingTargets.stream().anyMatch(target -> target.value() != null)) {
				throw Errors.duplicateConditionalEdgeError.exception(sourceId);
			}
			var newTargets = new ArrayList<>(existingTargets);
			newTargets.add(newEdge.target());
			edges.elements.set(index, new Edge(sourceId, newTargets));
		}
		else {
			edges.elements.add(newEdge);
		}

		return this;
	}

	public StateGraph addEdge(List<String> sourceIds, String targetId) throws GraphStateException {
		if (sourceIds == null || sourceIds.isEmpty()) {
			throw Errors.emptySourceNodeByEdge.exception(targetId);
		}
		for (String sourceId : sourceIds) {
			addEdge(sourceId, targetId);
		}
		return this;
	}

	public StateGraph addEdge(String sourceId, List<String> targetIds) throws GraphStateException {
		if (targetIds == null || targetIds.isEmpty()) {
			throw Errors.emptyTargetNodeByEdge.exception(sourceId);
		}
		for (String targetId : targetIds) {
			addEdge(sourceId, targetId);
		}
		return this;
	}

	/**
	 * Declares where all paths from a parallel fork converge. The join runs once
	 * after the selected branches complete and their writes have been merged.
	 * @param forkId source of the static or conditional parallel edges
	 * @param joinId the shared successor or {@link #END}
	 * @return this state graph
	 */
	public StateGraph addParallelJoin(String forkId, String joinId) {
		Objects.requireNonNull(forkId, "forkId");
		Objects.requireNonNull(joinId, "joinId");
		String previous = parallelJoins.putIfAbsent(forkId, joinId);
		if (previous != null && !previous.equals(joinId)) {
			throw new IllegalArgumentException("Parallel fork '%s' already joins at '%s'".formatted(forkId, previous));
		}
		return this;
	}

	/**
	 * Adds conditional edges to the graph based on the provided condition and mappings.
	 * @param sourceId the identifier of the source node
	 * @param condition the command action used to determine the target node
	 * @param mappings the mappings of conditions to target nodes
	 * @return this state graph instance
	 * @throws GraphStateException if the edge identifier is invalid, the mappings are
	 * empty, or the edge already exists
	 */
	public StateGraph addConditionalEdges(String sourceId, AsyncCommandAction condition, Map<String, String> mappings)
			throws GraphStateException {
		if (Objects.equals(sourceId, END)) {
			throw Errors.invalidEdgeIdentifier.exception(END);
		}
		if (mappings == null || mappings.isEmpty()) {
			throw Errors.edgeMappingIsEmpty.exception(sourceId);
		}

		var newEdge = new Edge(sourceId, new EdgeValue(EdgeCondition.single(condition, mappings)));

		if (edges.elements.contains(newEdge)) {
			throw Errors.duplicateConditionalEdgeError.exception(sourceId);
		}
		else {
			edges.elements.add(newEdge);
		}
		return this;
	}

	/**
	 * Adds conditional edges to the graph based on the provided edge action condition and
	 * mappings.
	 * @param sourceId the identifier of the source node
	 * @param condition the edge action used to determine the target node
	 * @param mappings the mappings of conditions to target nodes
	 * @return this state graph instance
	 * @throws GraphStateException if the edge identifier is invalid, the mappings are
	 * empty, or the edge already exists
	 */
	public StateGraph addConditionalEdges(String sourceId, AsyncEdgeAction condition, Map<String, String> mappings)
			throws GraphStateException {
		return addConditionalEdges(sourceId, AsyncCommandAction.of(condition), mappings);
	}


	/**
	 * Adds conditional edges to the graph based on the provided edge action with configuration and mappings.
	 * @param sourceId the identifier of the source node
	 * @param asyncEdgeActionWithConfig the edge action with configuration used to determine the target node
	 * @param mappings the mappings of conditions to target nodes
	 * @return this state graph instance
	 * @throws GraphStateException if the edge identifier is invalid, the mappings are
	 * empty, or the edge already exists
	 */
	public StateGraph addConditionalEdges(String sourceId, AsyncEdgeActionWithConfig asyncEdgeActionWithConfig, Map<String, String> mappings)
			throws GraphStateException {
		return addConditionalEdges(sourceId, AsyncCommandAction.of(asyncEdgeActionWithConfig), mappings);
	}

	/**
	 * Adds conditional edges to the graph that can route to multiple nodes in parallel.
	 * This method is used when the condition action can return multiple target nodes
	 * that should be executed in parallel.
	 * Mapped nodes with different successors can use {@link #addParallelJoin}
	 * to declare the convergence point explicitly.
	 *
	 * @param sourceId the identifier of the source node
	 * @param condition the multi-command action used to determine multiple target nodes
	 * @param mappings the mappings of conditions to target nodes
	 * @return this state graph instance
	 * @throws GraphStateException if the edge identifier is invalid, the mappings are
	 * empty, or the edge already exists
	 */
	public StateGraph addParallelConditionalEdges(String sourceId, AsyncMultiCommandAction condition, Map<String, String> mappings)
			throws GraphStateException {
		if (Objects.equals(sourceId, END)) {
			throw Errors.invalidEdgeIdentifier.exception(END);
		}
		if (mappings == null || mappings.isEmpty()) {
			throw Errors.edgeMappingIsEmpty.exception(sourceId);
		}

		var newEdge = new Edge(sourceId, new EdgeValue(EdgeCondition.multi(condition, mappings)));

		if (edges.elements.contains(newEdge)) {
			throw Errors.duplicateConditionalEdgeError.exception(sourceId);
		}
		else {
			edges.elements.add(newEdge);
		}
		return this;
	}

	/**
	 * Validates the structure of the graph ensuring all connections are valid.
	 * @throws GraphStateException if there are errors related to the graph state
	 */
	void validateGraph() throws GraphStateException {
		for (var node : nodes.elements) {
			node.validate();
		}

		var edgeStart = edges.edgeBySourceId(START).orElseThrow(Errors.missingEntryPoint::exception);

		edgeStart.validate(nodes);

		for (Edge edge : edges.elements) {
			edge.validate(nodes);
		}
		for (var join : parallelJoins.entrySet()) {
			var fork = edges.edgeBySourceId(join.getKey()).orElseThrow(() ->
					new GraphStateException("Parallel join references missing fork '" + join.getKey() + "'"));
			if (!fork.isParallel() && (fork.target().value() == null || !fork.target().value().isMultiCommand())) {
				throw new GraphStateException("Node '" + join.getKey() + "' has no parallel edge to join");
			}
			if (!END.equals(join.getValue()) && !nodes.anyMatchById(join.getValue())) {
				throw new GraphStateException("Parallel fork '%s' references missing join '%s'"
						.formatted(join.getKey(), join.getValue()));
			}
		}
	}

	/**
	 * Compiles the state graph into a compiled graph using the provided configuration.
	 * @param config the compile configuration
	 * @return a compiled graph
	 * @throws GraphStateException if there are errors related to the graph state
	 */
	public CompiledGraph compile(CompileConfig config) throws GraphStateException {
		Objects.requireNonNull(config, "config cannot be null");

		validateGraph();

		return new CompiledGraph(this, config);
	}

	/**
	 * Compiles the state graph into a compiled graph using a default configuration with
	 * memory saver.
	 * @return a compiled graph
	 * @throws GraphStateException if there are errors related to the graph state
	 */
	public CompiledGraph compile() throws GraphStateException {
		SaverConfig saverConfig = SaverConfig.builder()
			.register(new MemorySaver())
			.build();
		return compile(CompileConfig.builder().saverConfig(saverConfig).build());
	}

	/**
	 * Generates a drawable graph representation of the state graph.
	 * @param type the type of graph representation to generate
	 * @param title the title of the graph
	 * @param printConditionalEdges whether to include conditional edges in the output
	 * @return a diagram code of the state graph
	 */
	public GraphRepresentation getGraph(GraphRepresentation.Type type, String title, boolean printConditionalEdges) {
		String content = type.generator.generate(nodes, edges, title, printConditionalEdges);

		return new GraphRepresentation(type, content);
	}

	/**
	 * Generates a drawable graph representation of the state graph with conditional edges
	 * included.
	 * @param type the type of graph representation to generate
	 * @param title the title of the graph
	 * @return a diagram code of the state graph
	 */
	public GraphRepresentation getGraph(GraphRepresentation.Type type, String title) {
		String content = type.generator.generate(nodes, edges, title, true);

		return new GraphRepresentation(type, content);
	}

	/**
	 * Generates a drawable graph representation of the state graph using the graph's name
	 * as title.
	 * @param type the type of graph representation to generate
	 * @return a diagram code of the state graph
	 */
	public GraphRepresentation getGraph(GraphRepresentation.Type type) {
		String content = type.generator.generate(nodes, edges, name, true);

		return new GraphRepresentation(type, content);
	}

	/**
	 * Container for nodes in the graph.
	 */
	public static class Nodes {

		/**
		 * The collection of nodes.
		 */
		public final Set<Node> elements;

		/**
		 * Instantiates a new Nodes container with the provided elements.
		 * @param elements the elements to initialize
		 */
		public Nodes(Collection<Node> elements) {
			this.elements = new LinkedHashSet<>(elements);
		}

		/**
		 * Instantiates a new empty Nodes container.
		 */
		public Nodes() {
			this.elements = new LinkedHashSet<>();
		}

		/**
		 * Checks if any node matches the given identifier.
		 * @param id the identifier to match
		 * @return true if a matching node is found, false otherwise
		 */
		public boolean anyMatchById(String id) {
			return elements.stream().anyMatch(n -> Objects.equals(n.id(), id));
		}

		/**
		 * Returns a list of sub-state graph nodes.
		 * @return a list of sub-state graph nodes
		 */
		public List<SubStateGraphNode> onlySubStateGraphNodes() {
			return elements.stream()
				.filter(n -> n instanceof SubStateGraphNode)
				.map(n -> (SubStateGraphNode) n)
				.toList();
		}

		/**
		 * Returns a list of nodes excluding sub-state graph nodes.
		 * @return a list of nodes excluding sub-state graph nodes
		 */
		public List<Node> exceptSubStateGraphNodes() {
			return elements.stream().filter(n -> !(n instanceof SubStateGraphNode)).toList();
		}

	}

	/**
	 * Container for edges in the graph.
	 */
	public static class Edges {

		/**
		 * The collection of edges.
		 */
		public final List<Edge> elements;

		/**
		 * Instantiates a new Edges container with the provided elements.
		 * @param elements the elements to initialize
		 */
		public Edges(Collection<Edge> elements) {
			this.elements = new LinkedList<>(elements);
		}

		/**
		 * Instantiates a new empty Edges container.
		 */
		public Edges() {
			this.elements = new LinkedList<>();
		}

		/**
		 * Retrieves the first edge matching the specified source identifier.
		 * @param sourceId the source identifier to match
		 * @return an optional containing the matched edge, or empty if none found
		 */
		public Optional<Edge> edgeBySourceId(String sourceId) {
			return elements.stream().filter(e -> Objects.equals(e.sourceId(), sourceId)).findFirst();
		}

		/**
		 * Retrieves a list of edges targeting the specified node identifier.
		 * @param targetId the target identifier to match
		 * @return a list of edges targeting the specified identifier
		 */
		public List<Edge> edgesByTargetId(String targetId) {
			return elements.stream().filter(e -> e.anyMatchByTargetId(targetId)).toList();
		}

	}

}
