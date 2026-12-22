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
package com.alibaba.cloud.ai.graph.executor;

import com.alibaba.cloud.ai.graph.GraphRunnerContext;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.action.Send;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointWrite;
import com.alibaba.cloud.ai.graph.checkpoint.InterruptionCheckpointCodec;
import com.alibaba.cloud.ai.graph.internal.node.ParallelNode;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.function.UnaryOperator;

import static com.alibaba.cloud.ai.graph.checkpoint.CheckpointWrite.decode;
import static com.alibaba.cloud.ai.graph.checkpoint.CheckpointWrite.encode;

/**
 * Stores a parallel step's dispatch and completed writes in its predecessor checkpoint.
 */
public final class ParallelStepJournal {

	private static final String DISPATCH = "parallelDispatch";

	private static final String ROUTING_UPDATE = "parallelRoutingUpdate";

	private static final String COMPLETED_TASKS = "completedTasks";

	private static final String REVIEW_BASE = "parallelReviewBase";

	private static final String REVIEW_WRITES = "parallelReviewWrites";

	private static final String INTERRUPTED_TASKS = "interruptedTasks";

	private static final String PAUSED_WRITES = "pausedTaskWrites";

	private static final String TASK_ATTEMPTS = "taskAttempts";

	private static final String WINNING_WRITES = "winningTaskWrites";

	private static final String CHILD_CHECKPOINTS = "parallelChildCheckpoints";

	public static boolean hasProgress(Map<String, Object> runtime) {
		return runtime.containsKey(DISPATCH);
	}

	public static boolean hasPendingApproval(Map<String, Object> runtime) {
		return !runtime.containsKey(WINNING_WRITES) && !interruptedTasks(runtime).isEmpty();
	}

	private static boolean hasAfterActionReview(Map<String, Object> runtime) {
		// Older checkpoints identify an after-action pause by a completed task still awaiting feedback.
		return runtime.containsKey(REVIEW_WRITES)
				|| !Collections.disjoint(completedTasks(runtime).keySet(), interruptedTasks(runtime).keySet());
	}

	/** Keep completed branch writes from overwriting reviewer edits at the join. */
	public static void omitReviewedKeys(Map<String, Object> runtime, Set<String> keys) {
		if (keys.isEmpty() || !hasAfterActionReview(runtime)) {
			return;
		}
		var retained = new HashMap<>(completedTasks(runtime));
		retained.replaceAll((id, writes) -> mapWrites(writes, write -> CheckpointWrite.omitKeys(write, keys)));
		runtime.put(COMPLETED_TASKS, retained);
	}

	/** Keep each edit in order so the message reducer can apply it after the winning branch writes. */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> recordMessageEdits(Map<String, Object> runtime, Map<String, Object> state,
			Map<String, Object> edits, Map<String, KeyStrategy> strategies) {
		if (!hasAfterActionReview(runtime)) {
			return Map.of();
		}
		var messages = new HashMap<String, Object>();
		for (var key : edits.keySet()) {
			if (strategies.getOrDefault(key, KeyStrategy.REPLACE).getClass() == MessageIdStrategy.class) {
				messages.put(key, edits.get(key));
			}
		}
		if (!messages.isEmpty()) {
			var base = runtime.containsKey(REVIEW_BASE) ? decode((Map<String, Object>) runtime.get(REVIEW_BASE))
					: new HashMap<String, Object>();
			for (var key : messages.keySet()) {
				base.computeIfAbsent(key, k -> state.getOrDefault(k, OverAllState.MARK_FOR_REMOVAL));
			}
			runtime.put(REVIEW_BASE, encode(base));
			var writes = new ArrayList<>((List<Map<String, Object>>) runtime.getOrDefault(REVIEW_WRITES, List.of()));
			writes.add(encode(messages));
			runtime.put(REVIEW_WRITES, writes);
		}
		return messages;
	}

	@SuppressWarnings("unchecked")
	static void restoreReview(Map<String, Object> runtime, OverAllState state, List<Map<String, Object>> writes) {
		// Pending branches see the edited checkpoint. Only the join replays from the original history.
		if (runtime.get(REVIEW_BASE) instanceof Map<?, ?> base) {
			state.updateStateWithKeyStrategies(decode((Map<String, Object>) base), Map.of());
			writes.addAll(CheckpointWrite.decodeAll(runtime.get(REVIEW_WRITES)));
		}
	}

	public static Map<String, Object> copyForFork(Checkpoint source, String targetId, ForkChild forkChild) throws Exception {
		var runtime = new HashMap<>(source.runtimeData());
		if (!(runtime.get(DISPATCH) instanceof List<?> dispatch)) {
			return runtime;
		}
		var ids = new HashMap<String, String>();
		var pauses = interruptedTasks(runtime);
		var children = new HashMap<String, Map<String, Object>>();
		for (int index = 0; index < dispatch.size(); index++) {
			var task = (Map<?, ?>) dispatch.get(index);
			var node = (String) task.get("node");
			var from = GraphRunnerContext.taskId(source.getId(), index, node);
			var to = GraphRunnerContext.taskId(targetId, index, node);
			ids.put(from, to);
			if (!runtime.containsKey(WINNING_WRITES) && pauses.containsKey(from)) {
				var copied = forkChild.copy(node, from, to, ChildCheckpoint.decode(childCheckpoints(runtime).get(from)).orElse(null),
						InterruptionCheckpointCodec.decodePause(pauses.get(from)));
				if (copied != null) {
					children.put(to, copied.encode());
				}
			}
		}
		runtime.remove(CHILD_CHECKPOINTS);
		if (!children.isEmpty()) {
			runtime.put(CHILD_CHECKPOINTS, children);
		}
		for (String field : List.of(COMPLETED_TASKS, INTERRUPTED_TASKS, PAUSED_WRITES, TASK_ATTEMPTS)) {
			if (runtime.get(field) instanceof Map<?, ?> tasks) {
				var remapped = new HashMap<String, Object>();
				tasks.forEach((id, value) -> {
					if (ids.containsKey(id)) {
						remapped.put(ids.get(id), value);
					}
				});
				runtime.put(field, remapped);
			}
		}
		return runtime;
	}

	@FunctionalInterface
	public interface ForkChild {

		ChildCheckpoint copy(String node, String sourceTask, String targetTask, ChildCheckpoint child,
				InterruptionMetadata pause) throws Exception;

	}

	public static Optional<InterruptionMetadata> pendingInterruption(Checkpoint checkpoint) {
		var runtime = checkpoint.runtimeData();
		if (!hasPendingApproval(runtime)) {
			return Optional.empty();
		}
		var paused = interruptedTasks(runtime);
		var ordered = new ArrayList<InterruptionMetadata>();
		if (runtime.get(DISPATCH) instanceof List<?> dispatch) {
			for (int index = 0; index < dispatch.size(); index++) {
				var task = (Map<?, ?>) dispatch.get(index);
				var id = GraphRunnerContext.taskId(checkpoint.getId(), index, (String) task.get("node"));
				var interruption = paused.get(id);
				if (interruption != null) {
					ordered.add(InterruptionCheckpointCodec.decodePause(interruption));
				}
			}
		}
		return combineInterruptions(ordered);
	}

	static Optional<InterruptionMetadata> combineInterruptions(List<InterruptionMetadata> pauses) {
		var interruptions = new ArrayList<InterruptionMetadata>();
		for (var pause : pauses) {
			if (pause.pendingInterruptions().isEmpty()) {
				interruptions.add(pause);
			}
			else {
				interruptions.addAll(pause.pendingInterruptions());
			}
		}
		if (interruptions.isEmpty()) {
			return Optional.empty();
		}
		var first = interruptions.get(0);
		return Optional.of(interruptions.size() == 1 ? first : InterruptionMetadata.builder(first)
				.toolFeedbacks(first.toolFeedbacks()).pendingInterruptions(interruptions).build());
	}

	/** Converts the state writes nested in a checkpoint's parallel task journal. */
	public static Map<String, Object> mapStateWrites(Map<String, Object> runtime,
			UnaryOperator<Map<String, Object>> transform) {
		return mapStateWrites(runtime, transform, false);
	}

	@SuppressWarnings("unchecked")
	public static Map<String, Object> mapStateWrites(Map<String, Object> runtime,
			UnaryOperator<Map<String, Object>> transform, boolean includeInterruptionMetadata) {
		var result = new HashMap<>(runtime);
		if (result.get(DISPATCH) instanceof List<?> dispatch) {
			result.put(DISPATCH, dispatch.stream().map(task -> {
				var copy = new HashMap<>((Map<String, Object>) task);
				copy.computeIfPresent("input", (key, write) -> transform.apply((Map<String, Object>) write));
				return copy;
			}).toList());
		}
		result.computeIfPresent(ROUTING_UPDATE, (key, write) -> transform.apply((Map<String, Object>) write));
		result.computeIfPresent(REVIEW_BASE, (key, write) -> transform.apply((Map<String, Object>) write));
		result.computeIfPresent(REVIEW_WRITES, (key, writes) -> mapWrites(writes, transform));
		result.computeIfPresent(WINNING_WRITES, (key, writes) -> mapWrites(writes, transform));
		for (String field : List.of(COMPLETED_TASKS, PAUSED_WRITES, INTERRUPTED_TASKS)) {
			if (result.get(field) instanceof Map<?, ?> tasks) {
				var converted = new HashMap<String, Object>();
				tasks.forEach((id, payload) -> converted.put((String) id, INTERRUPTED_TASKS.equals(field)
						? InterruptionCheckpointCodec.mapStateWrites((Map<String, Object>) payload, transform,
								includeInterruptionMetadata)
						: mapWrites(payload, transform)));
				result.put(field, converted);
			}
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> mapWrites(Object writes, UnaryOperator<Map<String, Object>> transform) {
		return ((List<Map<String, Object>>) writes).stream().map(transform).toList();
	}
	private final GraphRunnerContext context;

	ParallelStepJournal(GraphRunnerContext context) {
		this.context = context;
	}

	void begin(ParallelNode.Execution execution) {
		if (context.stepCheckpointData().containsKey(DISPATCH)) {
			return;
		}
		context.updateStepCheckpoint(before -> withDispatch(execution, before));
	}

	private Map<String, Object> withDispatch(ParallelNode.Execution execution, Map<String, Object> before) {
		var after = new HashMap<>(before);
		if (!after.containsKey(DISPATCH)) {
			List<Map<String, Object>> dispatch = execution.branches().stream()
					.map(branch -> {
						for (String key : context.getCompiledGraph().compileConfig.untrackedCheckpointKeys()) {
							if (branch.input().containsKey(key)) {
								throw new UntrackedSendInputException(branch.nodeId(), key);
							}
						}
						return Map.<String, Object>of("node", branch.nodeId(), "input", encode(branch.input()));
					})
					.toList();
			after.put(DISPATCH, dispatch);
			after.put(ROUTING_UPDATE, encode(context.checkpointValues(execution.routingUpdate())));
		}
		return after;
	}

	@SuppressWarnings("unchecked")
	Optional<MultiCommand> restoreDispatch() {
		var data = context.stepPauseData();
		var dispatch = (List<Map<String, Object>>) data.get(DISPATCH);
		if (dispatch == null || dispatch.isEmpty()) {
			return Optional.empty();
		}
		List<Send> sends = dispatch.stream()
				.map(task -> new Send((String) task.get("node"), decode((Map<String, Object>) task.get("input"))))
				.toList();
		return Optional.of(MultiCommand.dispatch(sends, decode((Map<String, Object>) data.get(ROUTING_UPDATE))));
	}

	void saveWrites(String taskId, List<Map<String, Object>> writes) {
		context.updateStepCheckpoint(before -> withCompleted(before, taskId, writes));
	}

	void savePausedStepWrites(String taskId, List<Map<String, Object>> writes) {
		context.updateStepPauseCheckpoint(before -> withCompleted(before, taskId, writes));
	}

	private Map<String, Object> withCompleted(Map<String, Object> before, String taskId, List<Map<String, Object>> writes) {
		var completed = new HashMap<>(completedTasks(before));
		completed.put(taskId, encodeWrites(writes));
		var after = new HashMap<>(before);
		after.put(COMPLETED_TASKS, completed);
		var paused = new HashMap<>(interruptedTasks(before));
		paused.remove(taskId);
		after.put(INTERRUPTED_TASKS, paused);
		var pendingWrites = new HashMap<>(pausedWrites(before));
		pendingWrites.remove(taskId);
		after.put(PAUSED_WRITES, pendingWrites);
		var children = new HashMap<>(childCheckpoints(before));
		children.remove(taskId);
		after.put(CHILD_CHECKPOINTS, children);
		return after;
	}

	void saveInterruption(ParallelNode.Execution execution, String taskId, InterruptionMetadata interruption,
			List<Map<String, Object>> writes, ChildCheckpoint child, boolean afterAction) {
		context.updateStepPauseCheckpoint(before -> {
			if (before.containsKey(WINNING_WRITES)) {
				return before;
			}
			// An after-action pause still needs feedback, but the branch has already finished.
			if (afterAction) {
				before = withCompleted(before, taskId, writes);
				// Further edits may arrive while a different branch is still paused.
				before.putIfAbsent(REVIEW_WRITES, List.of());
			}
			var paused = new HashMap<>(interruptedTasks(before));
			paused.put(taskId, InterruptionCheckpointCodec.encodePause(interruption, context::checkpointValues));
			var after = withDispatch(execution, before);
			after.put(INTERRUPTED_TASKS, paused);
			if (child != null) {
				var children = new HashMap<>(childCheckpoints(before));
				children.put(taskId, child.encode());
				after.put(CHILD_CHECKPOINTS, children);
			}
			if (!afterAction && !writes.isEmpty()) {
				var pendingWrites = new HashMap<>(pausedWrites(before));
				pendingWrites.put(taskId, encodeWrites(writes));
				after.put(PAUSED_WRITES, pendingWrites);
			}
			return after;
		});
	}

	Optional<ChildCheckpoint> restoreChildCheckpoint(String taskId) {
		return ChildCheckpoint.decode(childCheckpoints(context.stepPauseData()).get(taskId));
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> childCheckpoints(Map<String, Object> runtime) {
		return (Map<String, Object>) runtime.getOrDefault(CHILD_CHECKPOINTS, Map.of());
	}

	public static Stream<String> retainedChildCheckpoints(Map<String, Object> runtime) {
		return childCheckpoints(runtime).values().stream().map(ChildCheckpoint::decode).flatMap(Optional::stream)
				.filter(ChildCheckpoint::retainedByParent).map(ChildCheckpoint::checkpointId);
	}

	Map<String, InterruptionMetadata> restoreInterruptions() {
		Map<String, InterruptionMetadata> restored = new HashMap<>();
		interruptedTasks(context.stepPauseData()).forEach(
				(taskId, data) -> restored.put(taskId, InterruptionCheckpointCodec.decodePause(data)));
		return restored;
	}

	Optional<List<Map<String, Object>>> restoreWrites(String taskId) {
		return Optional.ofNullable(completedTasks(context.stepPauseData()).get(taskId))
				.map(CheckpointWrite::decodeAll);
	}

	List<Map<String, Object>> restorePausedWrites(String taskId) {
		return CheckpointWrite.decodeAll(pausedWrites(context.stepPauseData()).get(taskId));
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> pausedWrites(Map<String, Object> data) {
		return (Map<String, Object>) data.getOrDefault(PAUSED_WRITES, Map.of());
	}

	Optional<List<Map<String, Object>>> restoreWinningWrites() {
		return Optional.ofNullable(context.stepPauseData().get(WINNING_WRITES)).map(CheckpointWrite::decodeAll);
	}

	void saveWinningWrites(List<Map<String, Object>> writes) {
		context.updateStepCheckpoint(before -> {
			var after = new HashMap<>(before);
			after.put(WINNING_WRITES, encodeWrites(writes));
			after.remove(INTERRUPTED_TASKS);
			after.remove(PAUSED_WRITES);
			after.remove(CHILD_CHECKPOINTS);
			return after;
		});
	}

	private List<Map<String, Object>> encodeWrites(List<Map<String, Object>> writes) {
		return writes.stream().map(context::checkpointValues).map(CheckpointWrite::encode).toList();
	}

	int attempts(String taskId) {
		return attempts(context.stepPauseData()).getOrDefault(taskId, 0).intValue();
	}

	void saveAttempt(String taskId, int attempt) {
		context.updateStepCheckpoint(before -> {
			var attempts = new HashMap<>(attempts(before));
			attempts.put(taskId, attempt);
			var after = new HashMap<>(before);
			after.put(TASK_ATTEMPTS, attempts);
			return after;
		});
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Number> attempts(Map<String, Object> data) {
		return (Map<String, Number>) data.getOrDefault(TASK_ATTEMPTS, Map.of());
	}

	@SuppressWarnings("unchecked")
	private static Map<String, List<Map<String, Object>>> completedTasks(Map<String, Object> data) {
		return (Map<String, List<Map<String, Object>>>) data.getOrDefault(COMPLETED_TASKS, Map.of());
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Map<String, Object>> interruptedTasks(Map<String, Object> data) {
		return (Map<String, Map<String, Object>>) data.getOrDefault(INTERRUPTED_TASKS, Map.of());
	}

	static final class UntrackedSendInputException extends IllegalArgumentException {

		UntrackedSendInputException(String node, String key) {
			super("Cannot persist Send to node '" + node + "' with untracked checkpoint key '" + key
					+ "'. Pass a durable reference or supply the key on resume.");
		}

	}

}
