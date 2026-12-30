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

import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.Command;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStateValues;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointWrite;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage.ReadLease;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.utils.SerializationUtils;
import com.alibaba.cloud.ai.graph.exception.Errors;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.exception.RunnableErrors;
import com.alibaba.cloud.ai.graph.executor.ParallelStepJournal;
import com.alibaba.cloud.ai.graph.internal.ParallelBranchPath;
import com.alibaba.cloud.ai.graph.internal.ParallelEdgeProcessor;
import com.alibaba.cloud.ai.graph.internal.edge.EdgeValue;
import com.alibaba.cloud.ai.graph.internal.node.ParallelNode;
import com.alibaba.cloud.ai.graph.internal.node.ConditionalParallelNode;
import com.alibaba.cloud.ai.graph.internal.node.Node;
import com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction;
import com.alibaba.cloud.ai.graph.internal.node.SubCompiledGraphNode;
import com.alibaba.cloud.ai.graph.scheduling.ScheduleConfig;
import com.alibaba.cloud.ai.graph.scheduling.ScheduledAgentTask;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.RunEventContext;
import com.alibaba.cloud.ai.graph.streaming.RunStream;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static java.lang.String.format;
import static java.util.stream.Collectors.toList;

/**
 * The type Compiled graph.
 */
public class CompiledGraph {

	private final CheckpointBlobs checkpointBlobs;

	private final CheckpointBlobStore blobStore;

	private final CheckpointStorage checkpointStorage;

	static final String CHECKPOINT_BLOB_RUN_LEASE = "_graph_checkpoint_blob_run_lease_";

	private static final Logger log = LoggerFactory.getLogger(CompiledGraph.class);

	private static String INTERRUPT_AFTER = "__INTERRUPTED__";

	/**
	 * The State graph.
	 */
	public final StateGraph stateGraph;

	/**
	 * The Compile config.
	 */
	public final CompileConfig compileConfig;

	/**
	 * The Node Factories - stores factory functions instead of instances to ensure
	 * thread safety.
	 */
	final Map<String, Node.ActionFactory> nodeFactories = new LinkedHashMap<>();

	private final Set<String> compiledSubgraphs = new LinkedHashSet<>();

	private final Map<String, Map<String, Node.ActionFactory>> parallelBranches = new HashMap<>();

	/**
	 * The Edges.
	 */
	final Map<String, EdgeValue> edges = new LinkedHashMap<>();

	private final Map<String, KeyStrategy> keyStrategyMap;

	private final List<KeyStrategyRule> keyStrategyRules;

	private final Set<String> untrackedFallbacks = new LinkedHashSet<>();

	private final ProcessedNodesEdgesAndConfig processedData;

	public List<String> inlineGraphPath(String nodeId) {
		return processedData.inlineGraphPaths().getOrDefault(nodeId, List.of());
	}

	private int maxIterations = 25;

	/**
	 * Constructs a CompiledGraph with the given StateGraph.
	 * 
	 * @param stateGraph    the StateGraph to be used in this CompiledGraph
	 * @param compileConfig the compile config
	 * @throws GraphStateException the graph state exception
	 */
	protected CompiledGraph(StateGraph stateGraph, CompileConfig compileConfig) throws GraphStateException {
		this.maxIterations = compileConfig.recursionLimit();
		this.stateGraph = stateGraph;
		this.blobStore = compileConfig.checkpointBlobStore().orElse(null);
		var saver = compileConfig.checkpointSaver().orElse(null);
		this.checkpointStorage = saver instanceof ManagedCheckpointSaver managed && managed.managedCheckpointsEnabled()
				? Objects.requireNonNull(managed.checkpointStorage(blobStore), "Managed saver must provide checkpoint storage")
				: null;
		if (blobStore != null && (checkpointStorage == null ? blobStore.requiresManagedSaver()
				: !checkpointStorage.supportsExternalCheckpoints())) {
			throw new IllegalArgumentException("Checkpoint offloading requires a compatible saver and blob store");
		}

		this.keyStrategyMap = stateGraph.getKeyStrategyFactory()
				.apply()
				.entrySet()
				.stream()
				.map(e -> Map.entry(e.getKey(), e.getValue()))
				.collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

		var resumeKeys = new LinkedHashSet<>(compileConfig.untrackedCheckpointKeys());
		this.processedData = ProcessedNodesEdgesAndConfig.process(stateGraph, compileConfig, resumeKeys);

		// set extra Key and KeyStrategy defined from sub Graphs (StateGraph)
		for (var entry : processedData.keyStrategyMap().entrySet()) {
			if (!this.keyStrategyMap.containsKey(entry.getKey())) {
				this.keyStrategyMap.put(entry.getKey(), entry.getValue());
			}
		}
		// The rules of the parent graph are added last, so that a rule of the parent
		// graph wins over a rule of a subgraph when both match the same key.
		var rules = new ArrayList<KeyStrategyRule>(processedData.keyStrategyRules());
		rules.addAll(stateGraph.getKeyStrategyFactory().rules());
		this.keyStrategyRules = List.copyOf(rules);
		// A child may need an input on resume. Only synthesize REPLACE after every
		// explicit strategy and matching rule has had a chance to handle that key.
		for (String key : resumeKeys) {
			if (!KeyStrategyResolver.contains(keyStrategyMap, keyStrategyRules, key)) {
				keyStrategyMap.put(key, KeyStrategy.REPLACE);
				untrackedFallbacks.add(key);
			}
		}

		var appendKeys = compileConfig.appendDeltaCheckpointKeys();
		var deltaKeys = compileConfig.deltaCheckpointKeys();
		if ((!appendKeys.isEmpty() || !deltaKeys.isEmpty())
				&& (checkpointStorage == null || !checkpointStorage.supportsExternalCheckpoints())) {
			throw new IllegalArgumentException("Delta checkpoint keys require transactional checkpoint offloading");
		}
		for (String key : appendKeys) {
			var strategy = KeyStrategyResolver.resolve(keyStrategyMap, keyStrategyRules, key);
			if (strategy == null || strategy.getClass() != AppendStrategy.class) {
				throw new IllegalArgumentException("Append delta checkpoint key '" + key + "' requires AppendStrategy");
			}
		}
		this.checkpointBlobs = blobStore == null ? null : new CheckpointBlobs(blobStore,
				compileConfig.externalCheckpointKeys(), stateGraph.getStateSerializer(), appendKeys, deltaKeys,
				keyStrategyMap, keyStrategyRules, compileConfig.checkpointDeltaReaders());

		// CHECK INTERRUPTIONS
		for (String interruption : processedData.interruptsBefore()) {
			if (!processedData.nodes().anyMatchById(interruption)) {
				throw Errors.interruptionNodeNotExist.exception(interruption);
			}
		}
		for (String interruption : processedData.interruptsAfter()) {
			if (!processedData.nodes().anyMatchById(interruption)) {
				throw Errors.interruptionNodeNotExist.exception(interruption);
			}
		}

		// RE-CREATE THE EVENTUALLY UPDATED COMPILE CONFIG
		this.compileConfig = CompileConfig.builder(compileConfig)
				.interruptsBefore(processedData.interruptsBefore())
				.interruptsAfter(processedData.interruptsAfter())
				.build();

		// STORE NODE FACTORIES - for thread safety, we store factories instead of
		// instances
		for (var n : processedData.nodes().elements) {
			var factory = n.actionFactory();
			Objects.requireNonNull(factory, format("action factory for node id '%s' is null!", n.id()));
			factory.validateConfiguration(this.compileConfig, Collections.unmodifiableMap(keyStrategyMap), keyStrategyRules);
			nodeFactories.put(n.id(), factory);
			if (n instanceof SubCompiledGraphNode) {
				compiledSubgraphs.add(n.id());
			}
		}

		var parallelEdges = new ParallelEdgeProcessor(processedData.edges());
		for (var edge : processedData.edges().elements) {
			String source = edge.sourceId();
			String declaredJoin = processedData.parallelJoins().get(source);
			if (edge.isParallel()) {
				var targets = edge.targets().stream().map(EdgeValue::id).toList();
				var plan = parallelEdges.plan(source, targets, declaredJoin);
				var actions = new ArrayList<AsyncNodeActionWithConfig>();
				var branches = new LinkedHashMap<String, Node.ActionFactory>();
				for (String target : targets) {
					var factory = branchFactory(source, target, plan);
					branches.put(target, factory);
					actions.add(factory.apply(this.compileConfig));
				}
				registerParallel(source, plan.join(), new ParallelNode(source, plan.join(), actions, targets), branches);
			}
			else if (edge.target().value() != null && edge.target().value().isMultiCommand()) {
				var condition = edge.target().value();
				var targets = new LinkedHashSet<>(condition.mappings().values());
				if (declaredJoin == null) {
					declaredJoin = immediateConditionalJoin(source, targets);
				}
				var plan = parallelEdges.plan(source, targets, declaredJoin);
				var branches = new LinkedHashMap<String, Node.ActionFactory>();
				targets.forEach(target -> branches.put(target, branchFactory(source, target, plan)));
				registerParallel(source, plan.join(), new ConditionalParallelNode(source, plan.join(), condition, branches), branches);
			}
			else {
				edges.put(source, edge.target());
			}
		}
	}

	private void registerParallel(String source, String join, Node fork, Map<String, Node.ActionFactory> branches) {
		nodeFactories.put(fork.id(), fork.actionFactory());
		parallelBranches.put(fork.id(), branches);
		edges.put(source, new EdgeValue(fork.id()));
		edges.put(fork.id(), new EdgeValue(join));
	}

	private String immediateConditionalJoin(String source, Set<String> branches) throws GraphStateException {
		var targets = new LinkedHashSet<String>();
		for (String branch : branches) {
			var next = processedData.edges().edgeBySourceId(branch);
			if (next.isEmpty() || next.get().isParallel() || next.get().target().id() == null) {
				throw new GraphStateException(
						"Parallel route from '%s' through '%s' requires an explicit join".formatted(source, branch));
			}
			targets.add(next.get().target().id());
		}
		if (targets.size() != 1) {
			throw Errors.illegalMultipleTargetsOnParallelNode.exception(source, targets.stream().sorted().toList());
		}
		return targets.iterator().next();
	}

	private Node.ActionFactory branchFactory(String fork, String target, ParallelEdgeProcessor.Plan plan) {
		if (target.equals(plan.join())) {
			return ignored -> (state, config) -> CompletableFuture.completedFuture(Map.of());
		}
		if (plan.directBranches().contains(target)) {
			return nodeFactories.get(target);
		}
		return ignored -> new PathAction(this, fork, new ParallelBranchPath(target, plan.join()));
	}

	private record PathAction(CompiledGraph graph, String fork, ParallelBranchPath path)
			implements ParallelBranchPath.Action {

		private String namespace() {
			return ParallelNode.formatNodeId(fork) + "/" + path.entry();
		}

		@Override
		public String getResumeSubGraphId() {
			return ResumableSubGraphAction.resumeSubGraphId(namespace());
		}

		@Override
		public ChildCheckpoint forkCheckpoint(CheckpointFork forkPlan, RunnableConfig source, RunnableConfig target,
				ChildCheckpoint child, InterruptionMetadata pause) throws Exception {
			return graph.forkSubgraphCheckpoint(forkPlan,
					ResumableSubGraphAction.childConfig(namespace(), source, graph.compileConfig, graph.compileConfig).build(),
					ResumableSubGraphAction.childConfig(namespace(), target, graph.compileConfig, graph.compileConfig).build(),
					child, pause);
		}

		@Override
		public CompletableFuture<Map<String, Object>> apply(OverAllState state, RunnableConfig parent) {
			var config = ResumableSubGraphAction.selectChildCheckpoint(namespace(), parent,
					ResumableSubGraphAction.childConfig(namespace(), parent, graph.compileConfig, graph.compileConfig).build());
			boolean resume = ResumableSubGraphAction.shouldResume(namespace(), parent);
			if (!resume && graph.compileConfig.taskCheckpoints()) {
				var childConfig = config;
				resume = graph.compileConfig.checkpointSaver().flatMap(saver -> saver.get(childConfig)).isPresent();
				if (resume) {
					config = config.withResume();
				}
			}
			var runner = new GraphRunner(graph, config, path);
			var inputs = state;
			if (resume) {
				var untracked = ResumableSubGraphAction.untrackedInputs(graph.compileConfig, state.data());
				inputs = graph.stateCreate(untracked, state.keyStrategies(), state.keyStrategyRules());
			}
			var result = runner.run(inputs);
			return CompletableFuture.completedFuture(Map.of(ResumableSubGraphAction.outputKeyToParent(namespace()),
					result));
		}

	}

	public Collection<StateSnapshot> getStateHistory(RunnableConfig config) {
		BaseCheckpointSaver saver = compileConfig.checkpointSaver()
				.orElseThrow(() -> (new IllegalStateException("Missing CheckpointSaver!")));

		var checkpoints = checkpointStorage == null ? saver.list(config) : checkpointStorage.readHistory(config);
		return checkpoints
				.stream()
				.map(this::restoreCheckpoint)
				.map(checkpoint -> StateSnapshot.of(keyStrategyMap, keyStrategyRules, checkpoint, config, stateGraph.getStateFactory()))
				.collect(toList());
	}

	public record StateHistoryPage(List<StateSnapshot> snapshots, Long nextBeforeSequence) {
	}

	/**
	 * Reads a latest-first page of active history with a managed saver. Use the
	 * returned cursor with the same thread for the next page.
	 */
	public StateHistoryPage getStateHistoryPage(RunnableConfig config, Long beforeSequence, int pageSize) {
		if (checkpointStorage == null) {
			throw new IllegalStateException("Paged checkpoint history requires a managed checkpoint saver");
		}
		var page = checkpointStorage.readHistoryPage(config, beforeSequence, pageSize);
		var snapshots = page.checkpoints().stream().map(this::restoreCheckpoint)
			.map(checkpoint -> StateSnapshot.of(keyStrategyMap, keyStrategyRules, checkpoint, config, stateGraph.getStateFactory()))
			.toList();
		return new StateHistoryPage(snapshots, page.nextBeforeSequence());
	}

	/**
	 * Returns the persisted approval request at the head of the given thread.
	 * The caller is responsible for authorizing access to the thread.
	 */
	public Optional<InterruptionMetadata> getPendingInterruption(RunnableConfig config) {
		var latest = config.withCheckPointId(null);
		return compileConfig.checkpointSaver().flatMap(saver -> readCheckpoint(saver, latest, null))
				.map(this::restoreCheckpoint)
				.flatMap(checkpoint -> GraphRunnerContext.savedInterruption(checkpoint,
						() -> StateSnapshot.of(keyStrategyMap, keyStrategyRules, checkpoint, latest, stateGraph.getStateFactory()).state()));
	}

	/**
	 * Same of {@link #stateOf(RunnableConfig)} but throws an IllegalStateException
	 * if
	 * checkpoint is not found.
	 * 
	 * @param config the RunnableConfig
	 * @return the StateSnapshot of the given RunnableConfig
	 * @throws IllegalStateException if the saver is not defined, or no checkpoint
	 *                               is
	 *                               found
	 */
	public StateSnapshot getState(RunnableConfig config) {
		return stateOf(config).orElseThrow(() -> (new IllegalStateException("Missing Checkpoint!")));
	}

	/**
	 * Get the StateSnapshot of the given RunnableConfig.
	 * 
	 * @param config the RunnableConfig
	 * @return an Optional of StateSnapshot of the given RunnableConfig
	 * @throws IllegalStateException if the saver is not defined
	 */
	public Optional<StateSnapshot> stateOf(RunnableConfig config) {
		BaseCheckpointSaver saver = compileConfig.checkpointSaver()
				.orElseThrow(() -> (new IllegalStateException("Missing CheckpointSaver!")));

		return readCheckpoint(saver, config, null)
				.map(this::restoreCheckpoint)
				.map(checkpoint -> StateSnapshot.of(keyStrategyMap, keyStrategyRules, checkpoint, config, stateGraph.getStateFactory()));

	}

	/**
	 * Update the state of the graph with the given values. If asNode is given, it
	 * will be
	 * used to determine the next node to run. If not given, the next node will be
	 * determined by the state graph.
	 * 
	 * @param config the RunnableConfig containing the graph state
	 * @param values the values to be updated
	 * @param asNode the node id to be used for the next node. can be null
	 * @return the updated RunnableConfig
	 * @throws Exception when something goes wrong
	 */
	public RunnableConfig updateState(RunnableConfig config, Map<String, Object> values, String asNode)
			throws Exception {
		return writeUpdatedCheckpoint(config, values, asNode, false);
	}

	/**
	 * Appends a new checkpoint derived from the selected checkpoint. The source
	 * remains available subject to the saver's history retention. Resume using the
	 * returned configuration to run the new branch.
	 * @param config the source thread and checkpoint
	 * @param values state changes for the new checkpoint
	 * @param asNode the node whose outgoing edges should be evaluated, or null to keep the saved destination
	 * @return the runnable configuration for the new checkpoint
	 * @throws Exception if routing or checkpoint storage fails
	 */
	public RunnableConfig forkState(RunnableConfig config, Map<String, Object> values, String asNode)
			throws Exception {
		return writeUpdatedCheckpoint(config, values, asNode, true);
	}

	private RunnableConfig writeUpdatedCheckpoint(RunnableConfig config, Map<String, Object> values, String asNode,
			boolean fork) throws Exception {
		BaseCheckpointSaver saver = compileConfig.checkpointSaver()
				.orElseThrow(() -> new IllegalStateException("Missing CheckpointSaver!"));
		try (var claim = requiresCheckpointExecutionLease(config) ? GraphRunner.claim(saver, config) : null;
				var forkPlan = fork ? new CheckpointFork() : null) {
			var run = claim == null ? config : claim.lease().configure(config);
			var source = loadCheckpoint(saver, run).map(this::restoreCheckpoint)
					.orElseThrow(() -> new IllegalStateException("Missing Checkpoint!"));
			// Keep the task ID for an empty update, but let the saver apply its retention policy.
			boolean emptyUpdate = !fork && asNode == null && (values == null || values.isEmpty());
			boolean reuse = emptyUpdate && compileConfig.taskCheckpoints() && !StateGraph.END.equals(source.getNextNodeId())
					&& (run.checkPointId().isEmpty() || loadCheckpoint(saver, run.withCheckPointId(null))
							.map(latest -> latest.getId().equals(source.getId())).orElse(false));
			var checkpoint = reuse ? source : updatedCheckpoint(source, run, values, asNode, forkPlan);
			if (forkPlan != null) {
				forkPlan.stage(this, saver, run, checkpoint);
				forkPlan.commit(checkpointStorage);
				return config.withCheckPointId(checkpoint.getId());
			}
			var writeConfig = checkpoint.getId().equals(source.getId()) ? run.withCheckPointId(source.getId()) : run;
			var stored = saveCheckpoint(saver, writeConfig, checkpoint).config();
			var result = RunnableConfig.builder(claim == null ? stored : config).checkPointId(checkpoint.getId());
			result.nextNode(asNode == null ? null : checkpoint.getNextNodeId());
			return result.build();
		}
	}

	private Checkpoint updatedCheckpoint(Checkpoint source, RunnableConfig config, Map<String, Object> values,
			String asNode, CheckpointFork fork) throws Exception {
		Checkpoint checkpoint = Checkpoint.copyOf(source).updateState(values, keyStrategyMap, keyStrategyRules);
		var route = asNode == null ? new Command(source.getNextNodeId(), checkpoint.getState())
				: nextNodeId(asNode, checkpoint.getState(), config);
		boolean paused = GraphRunnerContext.hasPendingApproval(source)
				|| Boolean.TRUE.equals(source.runtimeData().get(GraphRunnerContext.SUBGRAPH_PAUSED));
		boolean sameDestination = source.getNextNodeId().equals(route.gotoNode());
		if (paused && !sameDestination) {
			throw new IllegalArgumentException("Cannot change the destination of a checkpoint with pending task progress");
		}
		boolean resumable = sameDestination && (paused || ParallelStepJournal.hasProgress(source.runtimeData()));
		var id = fork == null && resumable ? source.getId() : checkpoint.getId();
		var routed = Checkpoint.builder().id(id).state(route.update())
				.nodeId(asNode == null ? source.getNodeId() : asNode).nextNodeId(route.gotoNode()).build()
				.withStorageMetadata(checkpoint.storageRevision(), checkpoint.blobReader());
		if (asNode == null || resumable) {
			var runtime = fork == null ? new HashMap<>(source.runtimeData())
					: forkRuntime(fork, source, routed.getId(), config, config);
			if (Boolean.TRUE.equals(runtime.get(GraphRunnerContext.SUBGRAPH_PAUSED))
					&& values != null && !checkpointValues(values).isEmpty()) {
				runtime.put(GraphRunnerContext.SUBGRAPH_PARENT_EDIT, true);
			}
			return routed.withRuntimeData(runtime);
		}
		return isCompiledSubgraph(route.gotoNode())
				? routed.withRuntimeData(Map.of(GraphRunnerContext.SUBGRAPH_PAUSED, false)) : routed;
	}

	private Map<String, Object> forkRuntime(CheckpointFork fork, Checkpoint source, String targetId, RunnableConfig from,
			RunnableConfig to)
			throws Exception {
		var next = source.getNextNodeId();
		var branches = parallelBranches.getOrDefault(next, Map.of());
		var runtime = ParallelStepJournal.copyForFork(source, targetId, (node, oldTask, newTask, reference, pause) -> {
			var factory = branches.get(node);
			if (factory == null) {
				throw new IllegalStateException("Missing branch '" + node + "' for checkpoint fork");
			}
			if (factory.apply(compileConfig) instanceof ResumableSubGraphAction child) {
				return child.forkCheckpoint(fork, withTask(from, oldTask), withTask(to, newTask), reference, pause);
			}
			return null;
		});
		if (Boolean.TRUE.equals(runtime.get(GraphRunnerContext.SUBGRAPH_PAUSED))
				&& getNodeAction(next) instanceof ResumableSubGraphAction child) {
			var oldTask = (String) runtime.get(GraphRunnerContext.SUBGRAPH_TASK_ID);
			if (oldTask == null && (compileConfig.taskCheckpoints() || compileConfig.nodePolicy(next).isPresent())) {
				oldTask = GraphRunnerContext.taskId(source.getId(), 0, next);
			}
			var newTask = GraphRunnerContext.taskId(targetId, 0, next);
			var reference = ChildCheckpoint.decode(runtime.get(ChildCheckpoint.KEY)).orElse(null);
			var copied = child.forkCheckpoint(fork, oldTask == null ? from : withTask(from, oldTask),
					withTask(to, newTask), reference, null);
			if (copied != null) {
				runtime.put(ChildCheckpoint.KEY, copied.encode());
			}
			runtime.put(GraphRunnerContext.SUBGRAPH_TASK_ID, newTask);
		}
		return runtime;
	}

	private RunnableConfig withTask(RunnableConfig config, String task) {
		return RunnableConfig.builder(config).addMetadata(RunnableConfig.TASK_ID_METADATA_KEY, task).build();
	}

	/** Copies the paused child into the fork's isolated task thread. */
	public ChildCheckpoint forkSubgraphCheckpoint(CheckpointFork fork, RunnableConfig from, RunnableConfig to,
			ChildCheckpoint reference, InterruptionMetadata pause) throws Exception {
		var saver = compileConfig.checkpointSaver().orElse(null);
		if (saver == null) {
			return null;
		}
		if (reference != null) {
			from = reference.select(from);
		}
		if (from.threadId().equals(to.threadId())) {
			throw new IllegalStateException("Checkpoint fork requires an isolated child thread");
		}
		if (requiresCheckpointExecutionLease(from)) {
			fork.claimSource(saver, from);
		}
		if (reference == null) {
			if (pause == null) {
				throw new IllegalStateException("Missing exact child checkpoint for fork");
			}
			var matching = saver.list(from).stream().filter(cp -> matchesChildPause(cp, pause)).limit(2).toList();
			if (matching.size() != 1) {
				throw new IllegalStateException("Missing exact child checkpoint for fork");
			}
			from = from.withCheckPointId(matching.get(0).getId());
		}
		var loaded = checkpointStorage == null ? loadCheckpoint(saver, from) : checkpointStorage.readForkSource(from);
		var source = loaded.map(this::restoreCheckpoint)
				.orElseThrow(() -> new IllegalStateException("Missing child checkpoint for fork"));
		var copy = Checkpoint.copyOf(source);
		fork.stage(this, saver, to, copy.withRuntimeData(forkRuntime(fork, source, copy.getId(), from, to)));
		return new ChildCheckpoint(to.threadId().orElse(BaseCheckpointSaver.THREAD_ID_DEFAULT), copy.getId(),
				checkpointStorage != null);
	}

	private static boolean matchesChildPause(Checkpoint checkpoint, InterruptionMetadata pause) {
		var saved = GraphRunnerContext.savedInterruption(checkpoint, () -> new OverAllState(checkpoint.getState()));
		if (saved.isPresent()) {
			var expected = pause.pendingInterruptions().isEmpty() ? List.of(pause) : pause.pendingInterruptions();
			return expected.stream().allMatch(interruption -> interruption.interruptionId()
					.filter(id -> GraphRunnerContext.matchesInterruption(saved.get(), id)).isPresent());
		}
		return pause.node().equals(checkpoint.getNextNodeId());
	}

	public static final class CheckpointFork implements AutoCloseable {

		private final Map<SourceThread, GraphRunner.ClaimedRun> claims = new LinkedHashMap<>();
		private final List<ForkCheckpoint> checkpoints = new ArrayList<>();

		private record SourceThread(Object scope, String thread) {
		}

		private record ForkCheckpoint(CompiledGraph graph, BaseCheckpointSaver saver, RunnableConfig config,
				Checkpoint checkpoint) {
		}

		private void claimSource(BaseCheckpointSaver saver, RunnableConfig config) throws Exception {
			var source = new SourceThread(saver.executionScope(), config.threadId().orElse(BaseCheckpointSaver.THREAD_ID_DEFAULT));
			if (!claims.containsKey(source)) {
				claims.put(source, GraphRunner.claim(saver, config));
			}
		}

		private void stage(CompiledGraph graph, BaseCheckpointSaver saver, RunnableConfig config, Checkpoint checkpoint) {
			checkpoints.add(new ForkCheckpoint(graph, saver, config.withCheckPointId(null), checkpoint));
		}

		private void commit(CheckpointStorage root) throws Exception {
			if (root != null) {
				var writes = new ArrayList<CheckpointStorage.ForkWrite>(checkpoints.size());
				for (int index = 0; index < checkpoints.size(); index++) {
					var entry = checkpoints.get(index);
					var storage = entry.graph().checkpointStorage;
					if (storage == null) {
						throw new IllegalArgumentException("A managed checkpoint fork requires transactional child savers");
					}
					var prepared = entry.graph().prepareCheckpoint(entry.checkpoint());
					writes.add(new CheckpointStorage.ForkWrite(storage, prepared.write(entry.config()),
							index < checkpoints.size() - 1));
				}
				root.commitFork(writes);
				return;
			}
			if (checkpoints.stream().anyMatch(entry -> entry.graph().checkpointStorage != null)) {
				throw new IllegalArgumentException("A managed child cannot participate in a fork with an unmanaged saver");
			}
			var written = new ArrayList<ForkCheckpoint>();
			try {
				for (var entry : checkpoints) {
					entry.graph().saveCheckpoint(entry.saver(), entry.config(), entry.checkpoint());
					written.add(entry);
				}
			}
			catch (Exception failure) {
				for (var entry : written) {
					try {
						entry.saver().release(entry.config());
					}
					catch (Exception cleanup) {
						failure.addSuppressed(cleanup);
					}
				}
				throw failure;
			}
		}

		@Override
		public void close() {
			claims.values().forEach(GraphRunner.ClaimedRun::close);
		}

	}

	Checkpoint restoreCheckpoint(Checkpoint checkpoint) {
		var untracked = compileConfig.untrackedCheckpointKeys();
		if (!untracked.isEmpty()) {
			var state = checkpointValues(checkpoint.getState());
			var runtime = checkpointRuntime(checkpoint.runtimeData());
			var references = new LinkedHashMap<>(checkpoint.externalValues());
			untracked.forEach(references::remove);
			boolean runtimeReferences = checkpoint.hasExternalFormat() && CheckpointBlobs.hasTaskReferences(runtime);
			checkpoint = checkpoint.withStoredState(state, runtime, references, runtimeReferences);
		}
		if (!checkpoint.hasExternalFormat()) {
			return checkpoint;
		}
		if (checkpointBlobs == null) {
			throw new IllegalStateException("This checkpoint requires a configured checkpoint blob store");
		}
		var reader = checkpoint.blobReader();
		CheckpointBlobStore.Reader loader = reader == null ? blobStore::get : reader;
		return checkpoint.withStoredState(checkpointBlobs.restore(checkpoint.getState(), checkpoint.externalValues(), loader),
				GraphRunnerContext.mapCheckpointRuntime(checkpoint.runtimeData(), write -> checkpointBlobs.readTaskValues(write, loader)),
				Map.of(), false);
	}

	Optional<Checkpoint> loadCheckpoint(BaseCheckpointSaver saver, RunnableConfig config) {
		return readCheckpoint(saver, config, blobRunLease(config));
	}

	private Optional<Checkpoint> readCheckpoint(BaseCheckpointSaver saver, RunnableConfig config, ReadLease lease) {
		return checkpointStorage == null ? saver.get(config) : checkpointStorage.readCheckpoint(config, lease);
	}

	ReadLease blobRunLease(RunnableConfig config) {
		if (checkpointStorage == null) {
			return null;
		}
		return config.metadata(CHECKPOINT_BLOB_RUN_LEASE).filter(ReadLease.class::isInstance).map(ReadLease.class::cast)
				.filter(checkpointStorage::ownsReadLease).orElse(null);
	}

	CheckpointStorage checkpointStorage() {
		return checkpointStorage;
	}

	boolean requiresCheckpointExecutionLease(RunnableConfig config) {
		return compileConfig.taskCheckpoints() || checkpointStorage != null
				&& compileConfig.checkpointSaver().orElseThrow() instanceof ManagedCheckpointSaver managed
				&& managed.requiresExecutionLease(config);
	}

	Map<String, Object> liveCheckpointValues(Map<String, Object> values) {
		var live = runtimeUntrackedValues(values);
		return checkpointBlobs == null ? live : checkpointBlobs.liveValues(live);
	}

	Map<String, Object> runtimeUntrackedValues(Map<String, Object> values) {
		return CheckpointStateValues.withUntrackedKeys(values, compileConfig.untrackedCheckpointKeys());
	}

	Map<String, Object> checkpointValues(Map<String, Object> values) {
		return CheckpointStateValues.omitKeys(values, compileConfig.untrackedCheckpointKeys());
	}

	private Map<String, Object> checkpointRuntime(Map<String, Object> runtime) {
		var untracked = compileConfig.untrackedCheckpointKeys();
		return untracked.isEmpty() || runtime.isEmpty() ? runtime
				: GraphRunnerContext.mapCheckpointRuntime(runtime, write -> CheckpointWrite.omitKeys(write, untracked), true);
	}

	Map<String, Object> checkpointSource(Map<String, Object> values) throws IOException, ClassNotFoundException {
		return checkpointBlobs == null ? copyCheckpointData(checkpointValues(values)) : values;
	}

	private Map<String, Object> copyCheckpointData(Map<String, Object> values) throws IOException, ClassNotFoundException {
		var serializer = stateGraph.getStateSerializer();
		return serializer.dataFromBytes(serializer.dataToBytes(values));
	}

	SavedCheckpoint saveCheckpoint(BaseCheckpointSaver saver, RunnableConfig config, Checkpoint checkpoint)
			throws Exception {
		var prepared = prepareCheckpoint(checkpoint);
		var stored = prepared.stored();
		var writer = prepared.writer();
		RunnableConfig nextConfig;
		if (checkpointStorage != null) {
			nextConfig = checkpointStorage.commit(prepared.write(config), blobRunLease(config));
		}
		else {
			if (writer != null) {
				writer.bodies().forEach(blobStore::putIfAbsent);
			}
			nextConfig = saver.put(config, stored);
		}
		if (writer == null) {
			return new SavedCheckpoint(nextConfig, stored);
		}
		writer.remember(checkpoint.getState(), stored.externalValues());
		return new SavedCheckpoint(nextConfig, restoreCheckpoint(stored));
	}

	private PreparedCheckpoint prepareCheckpoint(Checkpoint checkpoint) throws IOException, ClassNotFoundException {
		var durableState = checkpointValues(checkpoint.getState());
		var durableRuntime = checkpointRuntime(checkpoint.runtimeData());
		if (checkpointBlobs == null) {
			var stored = durableState == checkpoint.getState() && durableRuntime == checkpoint.runtimeData() ? checkpoint
					: checkpoint.withStoredState(durableState, durableRuntime, checkpoint.externalValues(),
							checkpoint.hasExternalFormat());
			return new PreparedCheckpoint(stored, null);
		}
		var writer = checkpointBlobs.writer();
		var values = writer.capture(durableState);
		var runtime = GraphRunnerContext.mapCheckpointRuntime(durableRuntime, writer::writeTaskValues);
		var inline = copyCheckpointData(values.inline());
		var stored = checkpoint.withStoredState(inline, runtime, values.references(), writer.externalized());
		return new PreparedCheckpoint(stored, writer);
	}

	private record PreparedCheckpoint(Checkpoint stored, CheckpointBlobs.Writer writer) {

		CheckpointStorage.Write write(RunnableConfig config) {
			return new CheckpointStorage.Write(config, stored, writer == null ? Map.of() : writer.bodies(),
					writer == null ? 0 : writer.encodedBytes());
		}

	}

	record SavedCheckpoint(RunnableConfig config, Checkpoint checkpoint) {
	}

	/** Precompiled child graphs may have independent checkpoint ownership. */
	public boolean hasCompiledSubgraphs() {
		return !compiledSubgraphs.isEmpty();
	}

	boolean isCompiledSubgraph(String nodeId) {
		return compiledSubgraphs.contains(nodeId);
	}

	boolean isParallelStep(String nodeId) {
		return parallelBranches.containsKey(nodeId);
	}

	/***
	 * Update the state of the graph with the given values.
	 * 
	 * @param config the RunnableConfig containing the graph state
	 * @param values the values to be updated
	 * @return the updated RunnableConfig
	 * @throws Exception when something goes wrong
	 */
	public RunnableConfig updateState(RunnableConfig config, Map<String, Object> values) throws Exception {
		return updateState(config, values, null);
	}



	private Command nextNodeId(EdgeValue route, Map<String, Object> state, String nodeId, RunnableConfig config)
			throws Exception {

		if (route == null) {
			throw RunnableErrors.missingEdge.exception(nodeId);
		}
		if (route.id() != null) {
			return new Command(route.id(), state);
		}
		if (route.value() != null) {
			OverAllState derefState = stateGraph.getStateFactory().apply(state);
			var edgeCondition = route.value();

			// Check if this is a multi-command action
			if (edgeCondition.isMultiCommand()) {
				// Multi-command action - route to ConditionalParallelNode
				String conditionalParallelNodeId = ParallelNode.formatNodeId(nodeId);
				return new Command(conditionalParallelNodeId, state);
			} else {
				// Single Command action
				var singleAction = edgeCondition.singleAction();
				var command = singleAction.apply(derefState, config).get();

				var newRoute = command.gotoNode();
				String result = route.value().mappings().get(newRoute);
				if (result == null) {
					throw RunnableErrors.missingNodeInEdgeMapping.exception(nodeId, newRoute);
				}

				var currentState = OverAllState.updateState(state, command.update(), keyStrategyMap, keyStrategyRules);
				return new Command(result, currentState);
			}
		}
		throw RunnableErrors.executionError.exception(format("invalid edge value for nodeId: [%s] !", nodeId));
	}

	/**
	 * Determines the next node ID based on the current node ID and state.
	 * 
	 * @param nodeId the current node ID
	 * @param state  the current state
	 * @return the next node command
	 * @throws Exception if there is an error determining the next node ID
	 */
	private Command nextNodeId(String nodeId, Map<String, Object> state, RunnableConfig config) throws Exception {
		return nextNodeId(edges.get(nodeId), state, nodeId, config);

	}

	private Command getEntryPoint(Map<String, Object> state, RunnableConfig config) throws Exception {
		var entryPoint = this.edges.get(START);
		return nextNodeId(entryPoint, state, "entryPoint", config);
	}

	private boolean shouldInterruptBefore(String nodeId, String previousNodeId) {
		if (previousNodeId == null) { // FIX RESUME ERROR
			return false;
		}
		return compileConfig.interruptsBefore().contains(nodeId);
	}

	private boolean shouldInterruptAfter(String nodeId, String previousNodeId) {
		if (nodeId == null || Objects.equals(nodeId, previousNodeId)) { // FIX RESUME
			// ERROR
			return false;
		}
		return (compileConfig.interruptBeforeEdge() && Objects.equals(nodeId, INTERRUPT_AFTER))
				|| compileConfig.interruptsAfter().contains(nodeId);
	}

	/**
	 * Gets initial state.
	 * 
	 * @param inputs the inputs
	 * @param config the config
	 * @return the initial state
	 */
	public Map<String, Object> getInitialState(Map<String, Object> inputs, RunnableConfig config) {
		return getInitialState(inputs, config, false);
	}

	Map<String, Object> getInitialState(Map<String, Object> inputs, RunnableConfig config, boolean checkPendingApproval) {
		return getInitialState(inputs, config, checkPendingApproval, keyStrategyMap, keyStrategyRules);
	}

	// Generated fallbacks must not hide rules provided by an invocation.
	Map<String, KeyStrategy> strategiesFor(List<KeyStrategyRule> rules) {
		if (rules == keyStrategyRules || untrackedFallbacks.isEmpty()) {
			return keyStrategyMap;
		}
		var strategies = new HashMap<>(keyStrategyMap);
		for (String key : untrackedFallbacks) {
			if (KeyStrategyResolver.contains(null, rules, key)) {
				strategies.remove(key, KeyStrategy.REPLACE);
			}
		}
		return strategies;
	}

	Map<String, Object> getInitialState(Map<String, Object> inputs, RunnableConfig config, boolean checkPendingApproval,
			Map<String, KeyStrategy> strategies, List<KeyStrategyRule> rules) {
		return compileConfig.checkpointSaver()
				.flatMap(saver -> loadCheckpoint(saver, config))
				.map(cp -> {
					if (checkPendingApproval && GraphRunnerContext.hasPendingApproval(cp)) {
						throw new IllegalStateException("The thread has a pending approval. Resume it before starting a new turn.");
					}
						return OverAllState.updateState(liveCheckpointValues(restoreCheckpoint(cp).getState()), inputs,
								strategies, rules);
				})
				.orElseGet(() -> OverAllState.updateState(new HashMap<>(), inputs, strategies, rules));
	}

	/**
	 * Clone state over all state.
	 * 
	 * @param data the data
	 * @return the over all state
	 */
	OverAllState cloneState(Map<String, Object> data, OverAllState overAllState)
			throws IOException, ClassNotFoundException {
		return new OverAllState(copyState(data), new HashMap<>(overAllState.keyStrategies()),
				overAllState.keyStrategyRules(), overAllState.getStore());
	}

	/**
	 * Clone state over all state.
	 * 
	 * @param data the data
	 * @return the over all state
	 */
	public OverAllState cloneState(Map<String, Object> data) throws IOException, ClassNotFoundException {
		return new OverAllState(copyState(data), new HashMap<>(getKeyStrategyMap()), getKeyStrategyRules(), null);
	}

	private Map<String, Object> copyState(Map<String, Object> data) throws IOException, ClassNotFoundException {
		var live = runtimeUntrackedValues(data);
		return live instanceof CheckpointStateValues ? SerializationUtils.deepCopyMap(live)
				: stateGraph.getStateSerializer().cloneObject(live).data();
	}

	/**
	 * Package-private access to nodes for ReactiveNodeGenerator.
	 */
	public AsyncNodeActionWithConfig getNodeAction(String nodeId) {
		Node.ActionFactory factory = nodeFactories.get(nodeId);
		try {
			return factory != null ? factory.apply(compileConfig) : null;
		} catch (GraphStateException e) {
			throw new RuntimeException(
					"Failed to create node action for nodeId: " + nodeId + ". Cause: " + e.getMessage(), e);
		}
	}

	/**
	 * Package-private access to edges for ReactiveNodeGenerator
	 */
	public EdgeValue getEdge(String nodeId) {
		return edges.get(nodeId);
	}

	/**
	 * Package-private access to keyStrategyMap for ReactiveNodeGenerator
	 */
	public Map<String, KeyStrategy> getKeyStrategyMap() {
		return keyStrategyMap;
	}

	/** Keys whose implicit replacement may be overridden by an enclosing graph. */
	public Set<String> resumeFallbackKeys() {
		return Set.copyOf(untrackedFallbacks);
	}

	/**
	 * Copy exact registrations for an enclosing graph. Replacement strategies generated
	 * solely for this graph's untracked keys are local to its checkpoint policy.
	 * @return a mutable copy that a subgraph adapter can project onto its outputs
	 */
	public Map<String, KeyStrategy> copyDeclaredKeyStrategies() {
		var declared = new HashMap<>(keyStrategyMap);
		for (String key : untrackedFallbacks) {
			declared.remove(key, KeyStrategy.REPLACE);
		}
		return declared;
	}

	/**
	 * The rules that apply a strategy to every state key matching a predicate.
	 * @return the rules of this graph
	 */
	public List<KeyStrategyRule> getKeyStrategyRules() {
		return keyStrategyRules;
	}

	/**
	 * Package-private access to maxIterations for ReactiveNodeGenerator
	 */
	public int getMaxIterations() {
		return maxIterations;
	}

	/**
	 * Sets the maximum number of iterations for the graph execution.
	 *
	 * @param maxIterations the maximum number of iterations
	 * @throws IllegalArgumentException if maxIterations is less than or equal to 0
	 * @deprecated use CompileConfig.recursionLimit() instead
	 */
	@Deprecated(forRemoval = true)
	public void setMaxIterations(int maxIterations) {
		if (maxIterations <= 0) {
			throw new IllegalArgumentException("maxIterations must be > 0!");
		}
		this.maxIterations = maxIterations;
	}

	public GraphResponse<NodeOutput> invokeAndGetResponse(Map<String, Object> inputs, RunnableConfig config) {
		return graphResponseStream(inputs, config).last().block();
	}

	public GraphResponse<NodeOutput> invokeAndGetResponse(OverAllState state, RunnableConfig config) {
		return graphResponseStream(state, config).last().block();
	}

	public Flux<GraphResponse<NodeOutput>> graphResponseStream(Map<String, Object> inputs, RunnableConfig config) {
		return graphResponseStream(stateCreate(inputs), config);
	}

	public Flux<GraphResponse<NodeOutput>> graphResponseStream(OverAllState state, RunnableConfig config) {
		Objects.requireNonNull(config, "config cannot be null");
		try {
			GraphRunner runner = new GraphRunner(this, config);
			return runner.run(state);
		} catch (Exception e) {
			return Flux.error(e);
		}
	}

	/**
	 * Creates a Flux stream of NodeOutput based on the provided inputs. This is the
	 * modern reactive approach using Project Reactor.
	 * 
	 * @param inputs the input map
	 * @param config the invoke configuration
	 * @return a Flux stream of NodeOutput
	 */
	public Flux<NodeOutput> stream(Map<String, Object> inputs, RunnableConfig config) {
		return streamFromInitialNode(stateCreate(inputs), config);
	}

	/** Streams one independent graph invocation per subscription. */
	public Flux<RunEvent> streamEvents(Map<String, Object> inputs, RunnableConfig config, StreamOptions options) {
		Objects.requireNonNull(config, "config cannot be null");
		Objects.requireNonNull(options, "options cannot be null");
		return RunEventContext.capture(options, events -> {
			var eventConfig = RunnableConfig.builder(config).eventContext(events).build();
			return new GraphRunner(this, eventConfig, null, false).run(stateCreate(inputs));
		});
	}

	public Flux<RunEvent> streamEvents(Map<String, Object> inputs, RunnableConfig config) {
		return streamEvents(inputs, config, StreamOptions.defaults());
	}

	public Flux<RunEvent> streamEvents(Map<String, Object> inputs) {
		return streamEvents(inputs, RunnableConfig.builder().build());
	}

	/** Creates an explicitly started invocation with shared, bounded projections. */
	public RunStream eventRun(Map<String, Object> inputs, RunnableConfig config, StreamOptions options) {
		return new RunStream(streamEvents(inputs, config, options), options.bufferCapacity());
	}

	/**
	 * Creates a Flux stream from an initial state.
	 * 
	 * @param overAllState the initial state
	 * @param config       the configuration
	 * @return a Flux stream of NodeOutput
	 */
	public Flux<NodeOutput> streamFromInitialNode(OverAllState overAllState, RunnableConfig config) {
		Objects.requireNonNull(config, "config cannot be null");
		try {
			GraphRunner runner = new GraphRunner(this, config);
			return flattenGraphResponsesPreservingOrder(runner.run(overAllState));
		} catch (Exception e) {
			return Flux.error(e);
		}
	}

	static Flux<NodeOutput> flattenGraphResponsesPreservingOrder(Flux<GraphResponse<NodeOutput>> responses) {
		return responses.flatMapSequential(data -> {
			if (data.isDone()) {
				if (data.resultValue().isPresent() && data.resultValue().get() instanceof NodeOutput) {
					return Flux.just((NodeOutput) data.resultValue().get());
				}
				else {
					return Flux.empty();
				}
			}
			if (data.isError()) {
				return Mono.fromFuture(data.getOutput()).onErrorMap(throwable -> throwable).flux();
			}

			return Mono.fromFuture(data.getOutput()).flux();
		});
	}

	/**
	 * Creates a Flux stream of NodeOutput based on the provided inputs.
	 * 
	 * @param inputs the input map
	 * @return a Flux stream of NodeOutput
	 */
	public Flux<NodeOutput> stream(Map<String, Object> inputs) {
		return stream(inputs, RunnableConfig.builder().build());
	}

	/**
	 * Creates a Flux stream with empty inputs.
	 * 
	 * @return a Flux stream of NodeOutput
	 */
	public Flux<NodeOutput> stream() {
		return stream(Map.of());
	}

	/**
	 * Creates a Flux stream for snapshots based on the provided inputs.
	 * 
	 * @param inputs the input map
	 * @param config the invoke configuration
	 * @return a Flux stream of NodeOutput containing snapshots
	 */
	public Flux<NodeOutput> streamSnapshots(Map<String, Object> inputs, RunnableConfig config) {
		Objects.requireNonNull(config, "config cannot be null");
		return stream(inputs, config.withStreamMode(StreamMode.SNAPSHOTS));
	}

	/**
	 * Calls the graph execution and returns the final state.
	 * <p>
	 * Checkpoint semantics: when a checkpoint saver is configured, this method resumes from
	 * a persisted checkpoint only when {@code config} explicitly requests it, either by
	 * carrying a concrete checkpoint id ({@link RunnableConfig#withCheckPointId(String)}) or
	 * by carrying resume metadata ({@link RunnableConfig#withResume()}). Calling
	 * {@code invoke(Map.of(), config)} with neither reuses the persisted state but restarts
	 * execution from {@code START}; use {@code invoke(Map.of(), config.withResume())} to
	 * continue from the latest checkpoint's next node without knowing its id.
	 *
	 * @param inputs the input map
	 * @param config the invoke configuration
	 * @return an Optional containing the final state
	 */
	public Optional<OverAllState> invoke(Map<String, Object> inputs, RunnableConfig config) {
		return Optional.ofNullable(stream(inputs, config).last().map(NodeOutput::state).block());
	}

	/**
	 * Calls the graph execution from initial state and returns the final state.
	 * 
	 * @param overAllState the initial state
	 * @param config       the configuration
	 * @return an Optional containing the final state
	 */
	public Optional<OverAllState> invoke(OverAllState overAllState, RunnableConfig config) {
		return Optional
				.ofNullable(streamFromInitialNode(overAllState, config).last().map(NodeOutput::state).block());
	}

	/**
	 * Calls the graph execution and returns the final state.
	 * 
	 * @param inputs the input map
	 * @return an Optional containing the final state
	 */
	public Optional<OverAllState> invoke(Map<String, Object> inputs) {
		return invoke(inputs, RunnableConfig.builder().build());
	}

	public Optional<NodeOutput> invokeAndGetOutput(OverAllState overAllState, RunnableConfig config) {
		return Optional.ofNullable(streamFromInitialNode(overAllState, config).last().block());
	}

	public Optional<NodeOutput> invokeAndGetOutput(Map<String, Object> inputs, RunnableConfig config) {
		return Optional.ofNullable(stream(inputs, config).last().block());
	}

	public Optional<NodeOutput> invokeAndGetOutput(Map<String, Object> inputs) {
		return invokeAndGetOutput(inputs, RunnableConfig.builder().build());
	}

	/**
	 * Schedule the graph execution with enhanced configuration options.
	 * 
	 * @param scheduleConfig the schedule configuration
	 * @return a ScheduledGraphExecution instance for managing the scheduled task
	 */
	public ScheduledAgentTask schedule(ScheduleConfig scheduleConfig) {
		return new ScheduledAgentTask(this, scheduleConfig).start();
	}

	private OverAllState stateCreate(Map<String, Object> inputs) {
		return stateCreate(inputs, getKeyStrategyMap(), getKeyStrategyRules());
	}

	private OverAllState stateCreate(Map<String, Object> inputs, Map<String, KeyStrategy> strategies,
			List<KeyStrategyRule> rules) {
		// Handle null inputs (resume scenarios)
		if (inputs == null) {
			inputs = new HashMap<>();
		}

		// Enforce Execution ID availability
		if (!inputs.containsKey(GraphLifecycleListener.EXECUTION_ID_KEY)) {
			Map<String, Object> newInputs = CheckpointStateValues.copy(inputs);
			newInputs.put(GraphLifecycleListener.EXECUTION_ID_KEY, java.util.UUID.randomUUID().toString());
			inputs = newInputs;
		}

		// Creates a new OverAllState instance using key strategies from the graph
		// and provided input data.
		return OverAllStateBuilder.builder()
				.withKeyStrategies(strategies)
				.withKeyStrategyRules(rules)
				.withData(runtimeUntrackedValues(inputs))
				.withStore(compileConfig.getStore())
				.build();
	}

	/**
	 * Get the last StateSnapshot of the given RunnableConfig.
	 * 
	 * @param config - the RunnableConfig
	 * @return the last StateSnapshot of the given RunnableConfig if any
	 */
	public Optional<StateSnapshot> lastStateOf(RunnableConfig config) {
		if (checkpointStorage != null) {
			return checkpointStorage.readLatest(config).map(this::restoreCheckpoint)
				.map(checkpoint -> StateSnapshot.of(keyStrategyMap, keyStrategyRules, checkpoint, config, stateGraph.getStateFactory()));
		}
		return getStateHistory(config).stream().findFirst();
	}

	/**
	 * Generates a drawable graph representation of the state graph.
	 * 
	 * @param type                  the type of graph representation to generate
	 * @param title                 the title of the graph
	 * @param printConditionalEdges whether to print conditional edges
	 * @return a diagram code of the state graph
	 */
	public GraphRepresentation getGraph(GraphRepresentation.Type type, String title, boolean printConditionalEdges) {

		String content = type.generator.generate(processedData.nodes(), processedData.edges(), title,
				printConditionalEdges);

		return new GraphRepresentation(type, content);
	}

	/**
	 * Generates a drawable graph representation of the state graph.
	 * 
	 * @param type  the type of graph representation to generate
	 * @param title the title of the graph
	 * @return a diagram code of the state graph
	 */
	public GraphRepresentation getGraph(GraphRepresentation.Type type, String title) {

		String content = type.generator.generate(processedData.nodes(), processedData.edges(), title, true);

		return new GraphRepresentation(type, content);
	}

	/**
	 * Generates a drawable graph representation of the state graph with default
	 * title.
	 * 
	 * @param type the type of graph representation to generate
	 * @return a diagram code of the state graph
	 */
	public GraphRepresentation getGraph(GraphRepresentation.Type type) {
		return getGraph(type, "Graph Diagram", true);
	}

	/**
	 * The enum Stream mode.
	 */
	public enum StreamMode {

		/**
		 * Values stream mode.
		 */
		VALUES,
		/**
		 * Snapshots stream mode.
		 */
		SNAPSHOTS

	}

}
