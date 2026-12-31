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
import com.alibaba.cloud.ai.graph.internal.edge.EdgeValue;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointWrite;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStateValues;
import com.alibaba.cloud.ai.graph.executor.ParallelStepJournal;
import com.alibaba.cloud.ai.graph.checkpoint.InterruptionCheckpointCodec;
import com.alibaba.cloud.ai.graph.exception.RunnableErrors;
import com.alibaba.cloud.ai.graph.internal.ParallelBranchPath;
import com.alibaba.cloud.ai.graph.internal.node.ParallelNode;
import com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction;
import com.alibaba.cloud.ai.graph.state.SequentialUpdates;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.alibaba.cloud.ai.graph.utils.SerializationUtils;
import com.alibaba.cloud.ai.graph.utils.SystemClock;
import com.alibaba.cloud.ai.graph.utils.TypeRef;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.Usage;

import org.springframework.util.CollectionUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.NODE_AFTER;
import static com.alibaba.cloud.ai.graph.StateGraph.NODE_BEFORE;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.StateGraph.ERROR;
import static java.lang.String.format;
import static java.util.Optional.ofNullable;

/**
 * Context class to manage the state during graph execution
 */
public class GraphRunnerContext {

	private static final String CHILD_CHECKPOINT_STORAGE = "_graph_child_checkpoint_storage_";

	public static final String INTERRUPT_AFTER = "__INTERRUPTED__";

	public static final String BRANCH_WRITES = "_graph_branch_writes_";

	// A false value records a checkpoint taken before the child ran. Older checkpoints have no flag.
	static final String SUBGRAPH_PAUSED = "_graph_subgraph_paused_";

	static final String SUBGRAPH_TASK_ID = "_graph_subgraph_task_id_";

	static final String SUBGRAPH_PARENT_EDIT = "_graph_subgraph_parent_edit_";

	private static final String PENDING_INTERRUPTION = "_graph_pending_interruption_";

	private static final Logger log = LoggerFactory.getLogger(GraphRunner.class);

	final CompiledGraph compiledGraph;

	final AtomicInteger iteration = new AtomicInteger(0);

	private final ParallelBranchPath branchPath;

	private final boolean snapshotNodeOutputs;

	private final List<Map<String, Object>> branchWrites = new ArrayList<>();

	private boolean captureWrites;

	private final UUID executionId = UUID.randomUUID();

	private final List<KeyStrategyRule> runtimeRules;

	private final Map<String, KeyStrategy> runtimeStrategies;

	private volatile Checkpoint currentCheckpoint;

	private boolean replayingHistoricalCheckpoint;

	private boolean hasCompletedNode;

	OverAllState overallState;

	RunnableConfig config;

	String currentNodeId;

	String nextNodeId;

	Usage tokenUsage;

	private final Map<Map<String, Object>, Optional<Message>> committedUpdateStateMessages = new IdentityHashMap<>();

	private SequentialUpdates lastNodeSequentialBatch;

	private Optional<Message> lastNodeSequentialMessage;

	String resumeFrom;

	ReturnFromEmbed returnFromEmbed;

	public GraphRunnerContext(OverAllState initialState, RunnableConfig config, CompiledGraph compiledGraph)
			throws Exception {
		this(initialState, config, compiledGraph, null, true);
	}

	GraphRunnerContext(OverAllState initialState, RunnableConfig config, CompiledGraph compiledGraph,
			ParallelBranchPath branchPath, boolean nodeOutputsRequested) throws Exception {
		this.compiledGraph = compiledGraph;
		var graphRules = compiledGraph.getKeyStrategyRules();
		var initialRules = initialState.keyStrategyRules();
		if (initialRules.isEmpty()) {
			this.runtimeRules = graphRules;
		}
		else if (initialRules.size() >= graphRules.size()
				&& initialRules.subList(0, graphRules.size()).equals(graphRules)) {
			// A branch snapshot already contains its enclosing graph's rules.
			this.runtimeRules = List.copyOf(initialRules);
		}
		else {
			var combined = new ArrayList<>(graphRules);
			combined.addAll(initialRules);
			this.runtimeRules = List.copyOf(combined);
		}
		this.runtimeStrategies = new HashMap<>(compiledGraph.getKeyStrategyMap());
		initialState.keyStrategies().forEach((key, strategy) -> {
			if (strategy == KeyStrategyResolver.UNTRACKED_FALLBACK) {
				runtimeStrategies.putIfAbsent(key, strategy);
			}
			else {
				runtimeStrategies.put(key, strategy);
			}
		});
		if (config.metadata(ChildCheckpoint.KEY).isPresent()) {
			config = RunnableConfig.builder(config).removeMetadata(ChildCheckpoint.KEY).build();
		}
		this.config = config;
		this.branchPath = branchPath;
		this.snapshotNodeOutputs = nodeOutputsRequested
				|| config.eventContext().filter(events -> events.enabled(RunEvent.Channel.VALUES)).isPresent();
		this.captureWrites = branchPath != null || isEmbeddedRun();

		// Decide whether this run continues from a persisted checkpoint or starts over
		// from START. A checkpoint is only resumed when the config explicitly asks for it,
		// either by carrying a concrete checkpoint id or by carrying resume metadata
		// (added via RunnableConfig.withResume() / RunnableConfig.builder(config).resume()).
		//
		// Note: passing a config that merely has a checkpoint saver / thread id (e.g.
		// invoke(Map.of(), config) without a checkpoint id and without resume metadata)
		// intentionally starts from START and only reuses the persisted state; it does NOT
		// continue from the latest checkpoint's next node. To resume from the latest
		// checkpoint without knowing its id, use config.withResume(). See RunnableConfig#withResume().
		if (config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY).isPresent() || config.checkPointId().isPresent()) {
			initializeFromResume(initialState, config);
		} else {
			initializeFromStart(initialState, config);
		}
	}

	private void initializeFromResume(OverAllState initialState, RunnableConfig config) {
		log.trace("RESUME REQUEST");

		var saver = compiledGraph.compileConfig.checkpointSaver()
				.orElseThrow(() -> new IllegalStateException("Resume request without a configured checkpoint saver!"));
		var checkpoint = compiledGraph.loadCheckpoint(saver, config).map(compiledGraph::restoreCheckpoint)
			.orElseThrow(() -> new IllegalStateException("Resume request without a valid checkpoint!"));
		config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY)
				.filter(RunnableConfig.ResumeIfPending.class::isInstance)
				.map(RunnableConfig.ResumeIfPending.class::cast).ifPresent(expected -> {
					if (END.equals(checkpoint.getNextNodeId()) || savedInterruption(checkpoint,
							() -> new OverAllState(checkpoint.getState()))
							.filter(pause -> matchesInterruption(pause, expected.interruptionId())).isEmpty()) {
						throw new IllegalArgumentException("No pending interruption with ID '" + expected.interruptionId() + "'");
					}
				});
		var feedbackId = config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY)
				.filter(InterruptionMetadata.class::isInstance).map(InterruptionMetadata.class::cast)
				.flatMap(InterruptionMetadata::interruptionId);
		boolean taskProgress = ParallelStepJournal.hasProgress(checkpoint.runtimeData());
		boolean historical = config.checkPointId().isPresent()
				&& (taskProgress || compiledGraph.compileConfig.taskCheckpoints() || feedbackId.isPresent())
				&& compiledGraph.loadCheckpoint(saver, config.withCheckPointId(null))
						.map(latest -> !latest.getId().equals(checkpoint.getId())).orElse(false);
		if (feedbackId.isPresent()) {
			var request = savedInterruption(checkpoint, () -> new OverAllState(checkpoint.getState()));
			if (historical || END.equals(checkpoint.getNextNodeId()) || (taskProgress && request.isEmpty())
					|| request.filter(pause -> !matchesInterruption(pause, feedbackId.get())).isPresent()) {
				throw new IllegalArgumentException("No pending interruption with ID '" + feedbackId.get() + "'");
			}
		}
		this.currentCheckpoint = checkpoint;
		if (captureWrites && checkpoint.runtimeData().containsKey(BRANCH_WRITES)) {
			branchWrites.addAll(checkpointWrites(checkpoint.runtimeData().get(BRANCH_WRITES)));
		}
		else if (branchPath == null) {
			// Earlier child checkpoints contain only a state snapshot.
			captureWrites = false;
		}
		this.replayingHistoricalCheckpoint = historical && (taskProgress || compiledGraph.compileConfig.taskCheckpoints());

		// Check edits against the same effective strategies that input() will use below.
		this.overallState = stateCreate(checkpoint.getState(), initialState);
		Object subgraphPaused = checkpoint.runtimeData().get(SUBGRAPH_PAUSED);
		if (!Boolean.FALSE.equals(subgraphPaused)
				&& compiledGraph.getNodeAction(checkpoint.getNextNodeId()) instanceof ResumableSubGraphAction resumableAction) {
			boolean useChildCheckpoint = Boolean.TRUE.equals(subgraphPaused)
					&& !Boolean.TRUE.equals(checkpoint.runtimeData().get(SUBGRAPH_PARENT_EDIT))
					&& initialState.data().keySet().stream()
						.filter(key -> !compiledGraph.compileConfig.untrackedCheckpointKeys().contains(key))
						.noneMatch(overallState::containStrategy);
			var resumed = RunnableConfig.builder(config)
					.checkPointId(null)
					.addMetadata(resumableAction.getResumeSubGraphId(), useChildCheckpoint
							? ResumableSubGraphAction.USE_CHILD_CHECKPOINT : Boolean.TRUE);
			ChildCheckpoint.decode(checkpoint.runtimeData().get(ChildCheckpoint.KEY))
					.ifPresent(child -> resumed.addMetadata(ChildCheckpoint.KEY, child));
			this.config = resumed.build();
			this.config.clearContext();
		} else {
			// Reset checkpoint id
			this.config = config.withCheckPointId(null);
		}

		this.currentNodeId = null;
		this.nextNodeId = checkpoint.getNextNodeId();
		this.overallState.input(initialState.data());
		this.resumeFrom = checkpoint.getNodeId();

		log.trace("RESUME FROM {}", checkpoint.getNodeId());
	}

	private void initializeFromStart(OverAllState initialState, RunnableConfig config) {
		log.trace("START");

		Map<String, Object> inputs = initialState.data();
		if (!CollectionUtils.isEmpty(inputs)) {
			// Simple validation without accessing protected method
			log.debug("Initializing with inputs: {}", inputs.keySet());
		}

		// A child starts from the parent state already materialized by its reducers.
		var values = inputs;
		if (!isParallelBranch() && !isEmbeddedRun()) {
			// Keep the original exact-only reduction path for graphs with no matching rules.
			values = runtimeRules.isEmpty() ? compiledGraph.getInitialState(inputs, config, true)
					: compiledGraph.getInitialState(inputs, config, true, runtimeStrategies, runtimeRules);
		}
		this.overallState = stateCreate(values, initialState);
		this.currentNodeId = START;
		this.nextNodeId = null;
	}

	// FIXME, duplicated method with CompiledGraph.stateCreate, need to have a
	// unified way of when and how to do OverallState creation.
	// This temporary fix is to make sure the message provided by user is always the
	// last element in the messages list.
	private OverAllState stateCreate(Map<String, Object> inputs, OverAllState initialState) {
		return OverAllStateBuilder.builder()
				.withKeyStrategies(runtimeStrategies)
				.withKeyStrategyRules(runtimeRules)
				.withData(compiledGraph.liveCheckpointValues(inputs))
				.withStore(initialState.getStore())
				.build();
	}

	// Helper methods
	public boolean shouldStop() {
		return nextNodeId == null && currentNodeId == null;
	}

	public boolean isMaxIterationsReached() {
		return iteration.incrementAndGet() > compiledGraph.getMaxIterations();
	}

	public boolean isStartNode() {
		return START.equals(currentNodeId);
	}

	public boolean isEndNode() {
		return END.equals(nextNodeId) || (branchPath != null && branchPath.join().equals(nextNodeId));
	}

	public boolean isParallelBranch() {
		return branchPath != null;
	}

	public boolean isEmbeddedRun() {
		return config.metadata(ResumableSubGraphAction.CAPTURE_WRITES).filter(Boolean.TRUE::equals).isPresent();
	}

	public boolean shouldInterrupt() {
		return shouldInterruptBefore(nextNodeId, currentNodeId) || shouldInterruptAfter(currentNodeId);
	}

	private boolean shouldInterruptBefore(String nodeId, String previousNodeId) {
		if (previousNodeId == null)
			return false;
		return compiledGraph.compileConfig.interruptsBefore().contains(nodeId);
	}

	private boolean shouldInterruptAfter(String nodeId) {
		// At entry and after a self-loop, the current and next node IDs match.
		if (!hasCompletedNode)
			return false;
		return (compiledGraph.compileConfig.interruptBeforeEdge() && Objects.equals(nodeId, INTERRUPT_AFTER))
				|| compiledGraph.compileConfig.interruptsAfter().contains(nodeId);
	}

	// ================================================================================================================
	// Node Action Methods
	// ================================================================================================================

	public AsyncNodeActionWithConfig getNodeAction(String nodeId) {
		return compiledGraph.getNodeAction(nodeId);
	}

	public Command getEntryPoint() throws Exception {
		return resolveEntryPoint().toFuture().get();
	}

	public Command nextNodeId(String nodeId, Map<String, Object> state) throws Exception {
		return resolveNextNode(nodeId, state).toFuture().get();
	}

	public Mono<Command> resolveEntryPoint() {
		if (branchPath != null) {
			return Mono.just(new Command(branchPath.entry(), overallState.data()));
		}
		return resolveNextNode(compiledGraph.getEdge(START), overallState.data(), START);
	}

	public Mono<Command> resolveNextNode(String nodeId, Map<String, Object> state) {
		return resolveNextNode(compiledGraph.getEdge(nodeId), state, nodeId);
	}

	private Mono<Command> resolveNextNode(EdgeValue route, Map<String, Object> state, String nodeId) {
		return Mono.defer(() -> {
			if (route == null) {
				return Mono.error(RunnableErrors.missingEdge.exception(nodeId));
			}
			if (route.id() != null) {
				return Mono.just(new Command(route.id(), state));
			}
			var condition = route.value();
			if (condition == null) {
				return Mono.error(RunnableErrors.executionError.exception(format("Invalid edge value for node '%s'", nodeId)));
			}
			if (condition.isMultiCommand()) {
				return Mono.just(new Command(ParallelNode.formatNodeId(nodeId), state));
			}
			return Mono.fromFuture(condition.singleAction().apply(overallState, config))
					.switchIfEmpty(Mono.error(RunnableErrors.executionError.exception(
							format("Conditional edge from node '%s' returned no command", nodeId))))
					.handle((command, sink) -> {
						String target = condition.mappings().get(command.gotoNode());
						if (target == null) {
							sink.error(RunnableErrors.missingNodeInEdgeMapping.exception(command.gotoNode(), nodeId));
						}
						else {
							mergeIntoCurrentState(command.update(), false);
							sink.next(new Command(target, state));
						}
					});
		});
	}

	// ================================================================================================================
	// Checkpoint Methods
	// ================================================================================================================

	public Optional<Checkpoint> addCheckpoint(String nodeId, String nextNodeId) throws Exception {
		return addCheckpoint(nodeId, nextNodeId, Map.of());
	}

	private Optional<Checkpoint> addCheckpoint(String nodeId, String nextNodeId, Map<String, Object> runtimeUpdate)
			throws Exception {
		return addCheckpoint(nodeId, nextNodeId, runtimeUpdate, false);
	}

	private Optional<Checkpoint> addCheckpoint(String nodeId, String nextNodeId, Map<String, Object> runtimeUpdate,
			boolean paused) throws Exception {
		if (branchPath != null && currentCheckpoint == null && !compiledGraph.compileConfig.taskCheckpoints()
				&& !paused && !compiledGraph.isParallelStep(nextNodeId)) {
			return Optional.empty();
		}
		if (compiledGraph.compileConfig.checkpointSaver().isPresent()) {
			var cp = Checkpoint.builder().nodeId(nodeId).state(compiledGraph.checkpointSource(overallState.data()))
					.nextNodeId(nextNodeId)
					.build();
			var runtime = new HashMap<>(branchCompletionMetadata());
			if (compiledGraph.isCompiledSubgraph(nextNodeId)) {
				runtime.put(SUBGRAPH_PAUSED, false);
			}
			runtime.putAll(runtimeUpdate);
			if (!runtime.isEmpty()) {
				cp = cp.withRuntimeData(runtime);
			}
			// Force checkPointId to null to ensure we append a new checkpoint instead of
			// replacing the current one
			RunnableConfig appendConfig = RunnableConfig.builder(config).checkPointId(null).build();
			var saved = compiledGraph.saveCheckpoint(compiledGraph.compileConfig.checkpointSaver().get(), appendConfig, cp);
			this.config = saved.config();
			cp = saved.checkpoint();
			this.currentCheckpoint = cp;
			this.replayingHistoricalCheckpoint = false;
			emitCheckpoint(cp);
			return Optional.of(cp);
		}
		return Optional.empty();
	}

	public Map<String, Object> branchCompletionMetadata() {
		return captureWrites ? Map.of(BRANCH_WRITES, List.copyOf(branchWrites)) : Map.of();
	}

	/** Runtime hints that can be omitted while upgraded writers still emit published bare state. */
	public static boolean canWriteBareCheckpoint(Map<String, Object> runtime) {
		return runtime.keySet().stream().allMatch(key -> key.equals(BRANCH_WRITES) || key.equals(SUBGRAPH_PAUSED)
				|| key.equals(SUBGRAPH_TASK_ID) || key.equals(SUBGRAPH_PARENT_EDIT) || key.equals(ChildCheckpoint.KEY));
	}

	public static Set<String> retainedChildCheckpoints(Map<String, Object> runtime) {
		var ids = new LinkedHashSet<String>();
		ChildCheckpoint.decode(runtime.get(ChildCheckpoint.KEY)).filter(ChildCheckpoint::retainedByParent)
				.ifPresent(child -> ids.add(child.checkpointId()));
		ParallelStepJournal.retainedChildCheckpoints(runtime).forEach(ids::add);
		return ids;
	}

	public static Map<String, Object> mapCheckpointRuntime(Map<String, Object> runtime,
			UnaryOperator<Map<String, Object>> transform) {
		return mapCheckpointRuntime(runtime, transform, false);
	}

	static Map<String, Object> mapCheckpointRuntime(Map<String, Object> runtime,
			UnaryOperator<Map<String, Object>> transform, boolean includeInterruptionMetadata) {
		var result = ParallelStepJournal.mapStateWrites(runtime, transform, includeInterruptionMetadata);
		result.computeIfPresent(BRANCH_WRITES, (key, writes) -> checkpointWrites(writes).stream().map(transform).toList());
		result.computeIfPresent(PENDING_INTERRUPTION,
				(key, request) -> InterruptionCheckpointCodec.mapStateWrites(checkpointMap(request), transform,
						includeInterruptionMetadata));
		return result;
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> checkpointWrites(Object writes) {
		return (List<Map<String, Object>>) writes;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> checkpointMap(Object value) {
		return (Map<String, Object>) value;
	}

	public void checkpointPausedNode() throws Exception {
		checkpointPausedNode(Map.of());
	}

	public void checkpointPendingInterruption(InterruptionMetadata interruption) throws Exception {
		checkpointPausedNode(Map.of(PENDING_INTERRUPTION,
				InterruptionCheckpointCodec.encodeRequest(interruption, this::checkpointValues)));
	}

	public Map<String, Object> checkpointValues(Map<String, Object> values) {
		return compiledGraph.checkpointValues(values);
	}

	public Map<String, Object> copyRuntimeValues(Map<String, Object> values) {
		return SerializationUtils.deepCopyMap(compiledGraph.runtimeUntrackedValues(values));
	}

	public Optional<InterruptionMetadata> pendingInterruption(OverAllState state) {
		if (currentCheckpoint != null && currentCheckpoint.getNextNodeId().equals(currentNodeId)) {
			return savedInterruption(currentCheckpoint, () -> state);
		}
		return Optional.empty();
	}

	static boolean hasPendingApproval(Checkpoint checkpoint) {
		return checkpoint.runtimeData().containsKey(PENDING_INTERRUPTION)
				|| ParallelStepJournal.hasPendingApproval(checkpoint.runtimeData());
	}

	@SuppressWarnings("unchecked")
	static Optional<InterruptionMetadata> savedInterruption(Checkpoint checkpoint, Supplier<OverAllState> state) {
		if (checkpoint.runtimeData().get(PENDING_INTERRUPTION) instanceof Map<?, ?> request) {
			return Optional.of(InterruptionCheckpointCodec.decodeRequest((Map<String, Object>) request, state.get()));
		}
		return ParallelStepJournal.pendingInterruption(checkpoint);
	}

	public static boolean matchesInterruption(InterruptionMetadata interruption, String id) {
		return interruption.interruptionId().filter(id::equals).isPresent()
				|| interruption.pendingInterruptions().stream().anyMatch(child -> matchesInterruption(child, id));
	}

	public void checkpointPausedSubgraph(ChildCheckpoint child) throws Exception {
		if (compiledGraph.isCompiledSubgraph(currentNodeId)) {
			var runtime = new HashMap<String, Object>();
			runtime.put(SUBGRAPH_PAUSED, true);
			if (child != null) {
				runtime.put(ChildCheckpoint.KEY, child.encode());
			}
			subgraphTaskId().or(() -> compiledGraph.compileConfig.taskCheckpoints()
					|| compiledGraph.compileConfig.nodePolicy(currentNodeId).isPresent()
					? Optional.of(branchTaskId(0, currentNodeId)) : config.taskId())
					.ifPresent(id -> runtime.put(SUBGRAPH_TASK_ID, id));
			checkpointPausedNode(runtime);
		}
	}

	public GraphResponse<NodeOutput> pauseResponse(InterruptionMetadata pause) throws Exception {
		if (isParallelBranch() && currentCheckpoint == null) {
			addCheckpoint(currentNodeId == null ? START : currentNodeId, nextNodeId, Map.of(), true);
		}
		if (currentCheckpoint == null || (!isEmbeddedRun() && !isParallelBranch())) {
			return GraphResponse.done(pause);
		}
		var child = new ChildCheckpoint(config.threadId().orElse(BaseCheckpointSaver.THREAD_ID_DEFAULT),
				currentCheckpoint.getId(), false);
		var response = GraphResponse.<NodeOutput>done(pause, Map.of(ChildCheckpoint.KEY, child.encode(), ChildCheckpoint.SAVER_KEY,
				compiledGraph.compileConfig.checkpointSaver().orElseThrow()));
		var storage = compiledGraph.checkpointStorage();
		if (storage != null) {
			response.addMetadata(CHILD_CHECKPOINT_STORAGE, storage);
		}
		return response;
	}

	public Optional<ChildCheckpoint> childCheckpoint(GraphResponse<?> response) {
		return ChildCheckpoint.decode(response.getMetadata(ChildCheckpoint.KEY)).map(child -> {
			var storage = compiledGraph.checkpointStorage();
			boolean local = storage != null
					&& response.getMetadata(CHILD_CHECKPOINT_STORAGE) instanceof CheckpointStorage childStorage
					&& storage.sharesTransactionWith(childStorage);
			return new ChildCheckpoint(child.threadId(), child.checkpointId(), local);
		});
	}

	public Optional<String> subgraphTaskId() {
		return Optional.ofNullable((String) stepPauseData().get(SUBGRAPH_TASK_ID));
	}

	private void checkpointPausedNode(Map<String, Object> runtimeUpdate) throws Exception {
		var saver = compiledGraph.compileConfig.checkpointSaver();
		if (saver.isEmpty()) {
			return;
		}
		if (currentCheckpoint == null || replayingHistoricalCheckpoint
				|| !currentNodeId.equals(currentCheckpoint.getNextNodeId())) {
			addCheckpoint(currentNodeId, currentNodeId, runtimeUpdate, true);
			return;
		}
		// Copying state can complete a sibling inline. Read its progress after the copy.
		var state = compiledGraph.checkpointSource(overallState.data());
		var source = currentCheckpoint;
		var runtime = new HashMap<>(source.runtimeData());
		runtime.putAll(branchCompletionMetadata());
		if (Boolean.TRUE.equals(runtimeUpdate.get(SUBGRAPH_PAUSED))) {
			runtime.remove(SUBGRAPH_PARENT_EDIT);
		}
		runtime.putAll(runtimeUpdate);
		var checkpoint = Checkpoint.builder().id(source.getId()).nodeId(source.getNodeId())
				.nextNodeId(currentNodeId).state(state).build().withRuntimeData(runtime)
				.withStorageMetadata(source.storageRevision(), source.blobReader());
		currentCheckpoint = compiledGraph.saveCheckpoint(saver.get(), config.withCheckPointId(checkpoint.getId()), checkpoint)
			.checkpoint();
		emitCheckpoint(currentCheckpoint);
	}

	private void emitCheckpoint(Checkpoint checkpoint) {
		config.eventContext().ifPresent(events -> events.emit(RunEvent.Type.CHECKPOINT_SAVED,
				new RunEvent.Checkpoint(checkpoint.getId(), checkpoint.getNodeId(), checkpoint.getNextNodeId())));
	}

	/**
	 * Builds a stable task identity within a persisted step or a single in-memory run.
	 */
	public String branchTaskId(int index, String nodeId) {
		String scope = currentCheckpoint == null || replayingHistoricalCheckpoint
				? executionId + ":" + iteration.get() : currentCheckpoint.getId();
		return taskId(scope, index, nodeId);
	}

	public static String taskId(String scope, int index, String nodeId) {
		String identity = scope + ":" + index + ":" + nodeId;
		return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
	}

	public synchronized Map<String, Object> stepCheckpointData() {
		return canWriteTaskProgress() ? currentCheckpoint.runtimeData() : Map.of();
	}

	public synchronized Map<String, Object> stepPauseData() {
		return canAccessStepCheckpoint() ? currentCheckpoint.runtimeData() : Map.of();
	}

	public synchronized void updateStepCheckpoint(UnaryOperator<Map<String, Object>> update) {
		if (canWriteTaskProgress()) {
			updateStepPauseCheckpoint(update);
		}
	}

	public synchronized void updateStepPauseCheckpoint(UnaryOperator<Map<String, Object>> update) {
		if (!canAccessStepCheckpoint()) {
			return;
		}
		var before = currentCheckpoint.runtimeData();
		var after = update.apply(before);
		if (after == before) {
			return;
		}
		var checkpoint = currentCheckpoint.withRuntimeData(after);
		try {
			this.currentCheckpoint = compiledGraph.saveCheckpoint(compiledGraph.compileConfig.checkpointSaver().orElseThrow(),
					config.withCheckPointId(checkpoint.getId()), checkpoint).checkpoint();
		}
		catch (Exception ex) {
			throw new IllegalStateException("Cannot checkpoint tasks for node '" + currentNodeId + "'", ex);
		}
	}

	private boolean canWriteTaskProgress() {
		return canAccessStepCheckpoint() && (compiledGraph.compileConfig.taskCheckpoints()
				|| ParallelStepJournal.hasProgress(currentCheckpoint.runtimeData()));
	}

	private boolean canAccessStepCheckpoint() {
		return currentCheckpoint != null
				&& !replayingHistoricalCheckpoint && currentCheckpoint.getNextNodeId().equals(currentNodeId);
	}

	public void clearHumanFeedback() {
		this.config = RunnableConfig.builder(config)
				.removeMetadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY)
				.removeMetadata(RunnableConfig.STATE_UPDATE_METADATA_KEY)
				.build();
	}

	// ================================================================================================================
	// Output Building Methods
	// ================================================================================================================

	public NodeOutput buildOutput(String nodeId, Optional<Checkpoint> checkpoint) throws Exception {
		if (checkpoint.isPresent() && config.streamMode() == CompiledGraph.StreamMode.SNAPSHOTS) {
			clearSequentialMessageTrackers();
			return StateSnapshot.of(overallState, checkpoint.get(), config,
					compiledGraph.stateGraph.getStateSerializer().stateFactory());
		}
		return buildNodeOutput(nodeId);
	}

	public StreamingOutput<?> buildStreamingOutput(Message message, Object originData, String nodeId, boolean streaming) {
		// Create StreamingOutput with chunk and originData
		OutputType outputType = OutputType.from(streaming, nodeId);
		StreamingOutput<?> output = new StreamingOutput<>(message, originData, nodeId,
				(String) config.metadata("_AGENT_").orElse(""), this.overallState, outputType);
		output.setSubGraph(true);
		return output;
	}

	public StreamingOutput<?> buildStreamingOutput(Object originData, String nodeId, boolean streaming) {
		// Create StreamingOutput with chunk only
		OutputType outputType = OutputType.from(streaming, nodeId);
		StreamingOutput<?> output = new StreamingOutput<>(originData, nodeId, (String) config.metadata("_AGENT_").orElse(""),
				this.overallState, outputType);
		output.setSubGraph(true);
		return output;
	}

	// Normal NodeOutput builders for nodes with normal message output.

	public NodeOutput buildNodeOutput(String nodeId) throws Exception {
		clearSequentialMessageTrackers();
		return NodeOutput.of(
				nodeId,
				(String) config.metadata("_AGENT_").orElse(""),
				nodeOutputState(),
				this.tokenUsage);
	}

	public OverAllState cloneState(Map<String, Object> data) throws Exception {
		if (runtimeRules.isEmpty()) {
			return compiledGraph.cloneState(data);
		}
		return compiledGraph.cloneState(data, overallState);
	}

	private OverAllState nodeOutputState() throws Exception {
		// A root event stream discards legacy node outputs. Only requested views need snapshots.
		return snapshotNodeOutputs ? cloneState(overallState.data()) : overallState;
	}

	// ================================================================================================================
	// Lifecycle Methods
	// ================================================================================================================

	public void doListeners(String scene, Exception e) {
		doListeners(scene, getCurrentNodeId(), e);
	}

	/**
	 * Notifies lifecycle listeners using an explicit node ID.
	 * @param scene the lifecycle scene
	 * @param nodeId the node associated with the lifecycle event
	 * @param e the error when the scene is {@link StateGraph#ERROR}
	 */
	public void doListeners(String scene, String nodeId, Exception e) {
		for (GraphLifecycleListener listener : compiledGraph.compileConfig.lifecycleListeners()) {
			try {
				switch (scene) {
					case START:
						listener.onStart(nodeId, getCurrentStateData(), config);
						break;
					case END:
						listener.onComplete(END, getCurrentStateData(), config);
						break;
					case NODE_BEFORE:
						listener.before(nodeId, getCurrentStateData(), config, SystemClock.now());
						break;
					case NODE_AFTER:
						listener.after(nodeId, getCurrentStateData(), config, SystemClock.now());
						break;
					case ERROR:
						listener.onError(nodeId, getCurrentStateData(), e, config);
						break;
				}
			} catch (Exception ex) {
				log.error("Error in listener", ex);
			}
		}
	}

	/**
	 * This method updates both the current state data and the overall state.
	 *
	 * @param updateState the state updates to apply
	 */
	public void mergeIntoCurrentState(Map<String, Object> updateState) {
		mergeIntoCurrentState(updateState, true);
	}

	private void mergeIntoCurrentState(Map<String, Object> updateState, boolean recordNodeOutput) {
		// Create a new map and filter out ChatResponse entries
		Map<String, Object> filteredState = findTokenUsageInDeltaState(updateState);
		SequentialUpdates sequentialMessages = !CheckpointStateValues.isDeferred(filteredState, "messages")
				&& filteredState.get("messages") instanceof SequentialUpdates seq ? seq : null;
		boolean shouldTrackSequential = sequentialMessages != null && recordNodeOutput;
		var write = captureWrites && !filteredState.isEmpty()
				? CheckpointWrite.encode(compiledGraph.runtimeUntrackedValues(filteredState)) : null;
		if (shouldTrackSequential) {
			Optional<Message> recorded = Optional.ofNullable(
					this.overallState.updateStateTrackingSequentialMessage(filteredState));
			this.committedUpdateStateMessages.clear();
			this.committedUpdateStateMessages.put(updateState, recorded);
			this.lastNodeSequentialBatch = sequentialMessages;
			this.lastNodeSequentialMessage = recorded;
		}
		else {
			this.overallState.updateState(filteredState);
		}
		if (write != null) {
			branchWrites.add(write);
		}
	}

	/**
	 * FIXME, this method is a temporary fix to separate Usage from state updates.
	 * works together with AgentLlmNode non-stream node.
	 */
	private Map<String, Object> findTokenUsageInDeltaState(Map<String, Object> updateState) {
		if (updateState.get("_TOKEN_USAGE_") instanceof Usage usage) {
			this.tokenUsage = usage;
			var filteredState = CheckpointStateValues.copy(updateState);
			filteredState.remove("_TOKEN_USAGE_");
			return filteredState;
		}
		return updateState;
	}

	// ================================================================================================================
	// Getter and Setter Methods
	// ================================================================================================================

	public String getCurrentNodeId() {
		return currentNodeId;
	}

	public void setCurrentNodeId(String nodeId) {
		this.currentNodeId = nodeId;
	}

	public String getNextNodeId() {
		return nextNodeId;
	}

	public void setNextNodeId(String nodeId) {
		this.nextNodeId = nodeId;
	}

	public Map<String, Object> getCurrentStateData() {
		return overallState.data();
	}

	public OverAllState getOverallState() {
		return overallState;
	}

	public void setOverallState(OverAllState state) {
		this.overallState = state;
	}

	public Map<String, KeyStrategy> getKeyStrategyMap() {
		return compiledGraph.getKeyStrategyMap();
	}

	public CompiledGraph getCompiledGraph() {
		return compiledGraph;
	}

	public RunnableConfig getConfig() {
		return config;
	}

	public void setConfig(RunnableConfig config) {
		this.config = config;
	}

	public String getResumeFrom() {
		return resumeFrom;
	}

	public void setResumeFrom(String resumeFrom) {
		this.resumeFrom = resumeFrom;
	}

	public Optional<String> getResumeFromAndReset() {
		final var result = ofNullable(resumeFrom);
		resumeFrom = null;
		return result;
	}

	public Optional<ReturnFromEmbed> getReturnFromEmbedAndReset() {
		var result = ofNullable(returnFromEmbed);
		returnFromEmbed = null;
		return result;
	}

	public Optional<InterruptionMetadata> pendingEmbeddedInterruption() {
		return ofNullable(returnFromEmbed).map(ReturnFromEmbed::value).filter(InterruptionMetadata.class::isInstance)
				.map(InterruptionMetadata.class::cast);
	}

	public void setReturnFromEmbedWithValue(Object value) {
		returnFromEmbed = new ReturnFromEmbed(value);
	}

	public record ReturnFromEmbed(Object value) {
		public <T> Optional<T> value(TypeRef<T> ref) {
			return ofNullable(value).flatMap(ref::cast);
		}
	}

	/**
	 * FIXME
	 * Below are duplicated methods. Need to have a unified way of streaming output
	 * to end user.
	 */
	public NodeOutput buildNodeOutputAndAddCheckpoint(Map<String, Object> updateStates) throws Exception {
		Optional<Checkpoint> cp = addCheckpoint(currentNodeId, nextNodeId);
		hasCompletedNode = true;
		return buildOutput(currentNodeId, updateStates, cp, false);
	}

	public NodeOutput buildOutput(String nodeId, Map<String, Object> updateStates, Optional<Checkpoint> checkpoint, boolean streaming)
			throws Exception {
		if (checkpoint.isPresent() && config.streamMode() == CompiledGraph.StreamMode.SNAPSHOTS) {
			clearSequentialMessageTrackers();
			return StateSnapshot.of(overallState, checkpoint.get(), config,
					compiledGraph.stateGraph.getStateSerializer().stateFactory());
		}
		return buildNodeOutput(nodeId, updateStates, streaming);
	}

	public NodeOutput buildNodeOutput(String nodeId, Map<String, Object> updateStates, boolean streaming) throws Exception {
		Message message = null;
		Optional<Message> recordedForMap = updateStates != null
				? this.committedUpdateStateMessages.remove(updateStates) : null;
		SequentialUpdates fallbackBatch = this.lastNodeSequentialBatch;
		Optional<Message> fallbackRecorded = this.lastNodeSequentialMessage;
		clearSequentialMessageTrackers();

		// Check if updateStates is not empty
		if (updateStates != null && !updateStates.isEmpty()) {
			Object messagesObj = updateStates.get("messages");
			if (messagesObj instanceof SequentialUpdates sequential) {
				if (recordedForMap != null) {
					message = recordedForMap.orElse(null);
				}
				else if (fallbackBatch == sequential && fallbackRecorded != null) {
					message = fallbackRecorded.orElse(null);
				}
				else {
					Map<String, KeyStrategy> activeStrategies = overallState != null
							? overallState.keyStrategies() : runtimeStrategies;
					List<KeyStrategyRule> activeRules = overallState != null
							? overallState.keyStrategyRules() : runtimeRules;
					KeyStrategy messageStrategy = KeyStrategyResolver.resolve(activeStrategies, activeRules,
							"messages");
					if (messageStrategy == null) {
						messageStrategy = KeyStrategy.REPLACE;
					}
					if (isBuiltInPureMessageStrategy(messageStrategy)) {
						message = OverAllState.applySequentialUpdates(null, sequential, messageStrategy)
								.lastEmittedMessage();
					}
				}
			}
			else {
				message = findLastMessage(messagesObj);
			}
		}

		OutputType outputType = OutputType.from(streaming, nodeId);

		if (message != null) {
			return new StreamingOutput<>(message, nodeId, (String) config.metadata("_AGENT_").orElse(""),
					nodeOutputState(), tokenUsage, outputType);
		} else {
			return new StreamingOutput<>(nodeId, (String) config.metadata("_AGENT_").orElse(""),
					nodeOutputState(), tokenUsage, outputType);
		}
	}

	private static Message findLastMessage(Object messagesObj) {
		if (messagesObj == null || messagesObj == OverAllState.MARK_FOR_REMOVAL) {
			return null;
		}
		if (messagesObj instanceof Message singleMessage) {
			return singleMessage;
		}
		if (messagesObj instanceof List<?> messagesList && !messagesList.isEmpty()) {
			// Iterate backwards to find the last Message, skipping non-Message
			// markers such as RemoveByHash that may be appended after the actual
			// message (e.g. in HITL partial tool-response handling).
			for (int i = messagesList.size() - 1; i >= 0; i--) {
				Message nested = findLastMessage(messagesList.get(i));
				if (nested != null) {
					return nested;
				}
			}
		}
		return null;
	}

	private void clearSequentialMessageTrackers() {
		this.committedUpdateStateMessages.clear();
		this.lastNodeSequentialBatch = null;
		this.lastNodeSequentialMessage = null;
	}

	private static boolean isBuiltInPureMessageStrategy(KeyStrategy strategy) {
		if (strategy == KeyStrategy.REPLACE) {
			return true;
		}
		Class<?> type = strategy.getClass();
		return type == ReplaceStrategy.class || type == AppendStrategy.class || type == MessageIdStrategy.class;
	}

}
