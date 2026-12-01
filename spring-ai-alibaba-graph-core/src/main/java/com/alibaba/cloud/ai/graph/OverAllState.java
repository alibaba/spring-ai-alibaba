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

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStateValues;
import com.alibaba.cloud.ai.graph.state.AppenderChannel;
import com.alibaba.cloud.ai.graph.state.RemoveByHash;
import com.alibaba.cloud.ai.graph.state.RemoveByValue;
import com.alibaba.cloud.ai.graph.state.RemoveMessage;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;
import com.alibaba.cloud.ai.graph.state.SequentialUpdates;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.store.Store;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.util.JsonHelper;
import org.springframework.util.CollectionUtils;

import java.io.Serializable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.stream.Collector;
import java.util.stream.Stream;

import static com.alibaba.cloud.ai.graph.utils.CollectionsUtils.entryOf;
import static com.alibaba.cloud.ai.graph.utils.SerializationUtils.deepCopyMap;
import static java.util.Collections.unmodifiableMap;
import static java.util.Optional.ofNullable;

/**
 * Represents the overall state of a graph or workflow execution.
 *
 * <p>
 * {@link OverAllState} acts as a central container for holding and managing shared data
 * across nodes in a graph-based processing pipeline. It supports key-value data storage
 * with customizable update strategies ({@link KeyStrategy}) per key, allowing flexible
 * merging or replacement logic. This class is serializable, making it suitable for
 * persistence, checkpointing, or cross-node communication.
 * </p>
 *
 * <h2>Main Features</h2>
 * <ul>
 * <li><strong>Data Management:</strong> Stores arbitrary typed data using a map
 * structure.</li>
 * <li><strong>Key Strategy Support:</strong> Associates each key with a strategy to
 * control how new values are merged with existing ones.</li>
 * <li><strong>Resume Mode:</strong> Supports a resume flag indicating whether the state
 * is used for resuming execution.</li>
 * <li><strong>Immutable Views:</strong> Provides unmodifiable views of data and
 * strategies via {@link #data()} and {@link #keyStrategies()}.</li>
 * <li><strong>Snapshots:</strong> Allows creating snapshots of the current state via
 * {@link #snapShot()}.</li>
 * <li><strong>Human Feedback:</strong> Supports integration of human feedback and
 * interruption messages during execution.</li>
 * </ul>
 *
 * <h2>Construction Options</h2>
 * <ul>
 * <li>Default constructor: registers the default input key and replace strategy
 * automatically.</li>
 * <li>Constructor with data: initializes from an existing map of state data.</li>
 * <li>Constructor with resume flag: creates a state marked for resuming execution.</li>
 * <li>Full constructor: allows full customization of data, strategies, and resume
 * status.</li>
 * </ul>
 *
 * <h2>Thread Safety</h2> This class is not thread-safe. External synchronization is
 * required if accessed concurrently.
 *
 * @author disaster
 * @since 1.0.0.1
 */
public final class OverAllState implements Serializable {
	public static final Object MARK_FOR_REMOVAL = new Object();

	/**
	 * Internal map storing the actual state data. All get/set operations on state values
	 * go through this map.
	 */
	private final Map<String, Object> data;

	private transient Message lastSequentialMessage;

	/**
	 * Mapping of keys to their respective update strategies. Determines how values for
	 * each key should be merged or updated.
	 */
	private final Map<String, KeyStrategy> keyStrategies;

	/**
	 * Rules that apply a strategy to every state key matching a predicate. They are kept
	 * apart from the exact keys, because a rule applies to a shape of keys rather than
	 * to one key.
	 */
	private List<KeyStrategyRule> keyStrategyRules;

	/**
	 * Store instance for long-term memory storage across different executions.
	 */
	private Store store;

	/**
	 * The default key used for standard input injection into the state. Typically used
	 * when initializing the state with user or external input.
	 */
	public static final String DEFAULT_INPUT_KEY = "input";

	/**
	 * Reset.
	 */
	public void reset() {
		this.data.clear();
	}

	/**
	 * Copies state for an isolated execution branch. State values must be immutable
	 * or supported by the state copy utility.
	 * @return the state snapshot
	 */
	public Optional<OverAllState> snapShot() {
		return Optional.of(new OverAllState(deepCopyMap(this.data), new HashMap<>(this.keyStrategies),
				this.keyStrategyRules, this.store));
	}

	/**
	 * Instantiates a new Over all state.
	 * @param data the data
	 */
	public OverAllState(Map<String, Object> data) {
		this.data = copyData(data);
		this.keyStrategies = new HashMap<>();
		this.keyStrategyRules = KeyStrategyRule.NONE;
	}

	/**
	 * Instantiates a new Over all state with Store.
	 * @param data the data
	 * @param store the store instance
	 */
	public OverAllState(Map<String, Object> data, Store store) {
		this.data = copyData(data);
		this.keyStrategies = new HashMap<>();
		this.keyStrategyRules = KeyStrategyRule.NONE;
		this.store = store;
	}

	/**
	 * Instantiates a new Over all state.
	 */
	public OverAllState() {
		this.data = new HashMap<>();
		this.keyStrategies = new HashMap<>();
		this.keyStrategyRules = KeyStrategyRule.NONE;
		this.registerKeyAndStrategy(OverAllState.DEFAULT_INPUT_KEY, new ReplaceStrategy());
	}

	/**
	 * Instantiates a new Over all state with Store.
	 * @param store the store instance
	 */
	public OverAllState(Store store) {
		this.data = new HashMap<>();
		this.keyStrategies = new HashMap<>();
		this.keyStrategyRules = KeyStrategyRule.NONE;
		this.registerKeyAndStrategy(OverAllState.DEFAULT_INPUT_KEY, new ReplaceStrategy());
		this.store = store;
	}

	/**
	 * Instantiates a new Over all state.
	 * @param data the data
	 * @param keyStrategies the key strategies
	 */
	protected OverAllState(Map<String, Object> data, Map<String, KeyStrategy> keyStrategies) {
		this(data, keyStrategies, KeyStrategyRule.NONE, null);
	}

	/**
	 * Instantiates a new Over all state with Store.
	 * @param data the data
	 * @param keyStrategies the key strategies
	 * @param store the store instance
	 */
	protected OverAllState(Map<String, Object> data, Map<String, KeyStrategy> keyStrategies,
			Store store) {
		this(data, keyStrategies, KeyStrategyRule.NONE, store);
	}

	/**
	 * Instantiates a new Over all state with Store.
	 * @param data the data
	 * @param keyStrategies the key strategies
	 * @param keyStrategyRules the rules that apply to the matching state keys
	 * @param store the store instance
	 */
	protected OverAllState(Map<String, Object> data, Map<String, KeyStrategy> keyStrategies,
			List<KeyStrategyRule> keyStrategyRules, Store store) {
		this.data = copyData(data);
		this.keyStrategies = keyStrategies != null ? keyStrategies : new HashMap<>();
		this.keyStrategyRules = keyStrategyRules != null ? List.copyOf(keyStrategyRules) : KeyStrategyRule.NONE;
		this.registerKeyAndStrategy(OverAllState.DEFAULT_INPUT_KEY, new ReplaceStrategy());
		this.store = store;
	}

	private static Map<String, Object> copyData(Map<String, Object> data) {
		return data instanceof CheckpointStateValues ? CheckpointStateValues.copy(data)
				: data == null ? new HashMap<>() : new HashMap<>(data);
	}

	/**
	 * Clears all data in the current state, leaving key strategies, resume flag, and
	 * human feedback intact.
	 */
	public void clear() {
		this.data.clear();
	}

	/**
	 * Replaces the current state's contents with the provided state.
	 * <p>
	 * This method effectively copies all data, key strategies, resume flag, human
	 * feedback, and Store from the provided state to this state.
	 * @param overAllState the state to copy from
	 */
	public void cover(OverAllState overAllState) {
		this.keyStrategies.clear();
		this.keyStrategies.putAll(overAllState.keyStrategies());
		this.keyStrategyRules = overAllState.keyStrategyRules();
		this.data.clear();
		if (data instanceof CheckpointStateValues) {
			CheckpointStateValues.copyEntries(data, overAllState.data());
		}
		else {
			this.data.putAll(overAllState.data());
		}
		this.store = overAllState.store;
	}

	/**
	 * Inputs over all state.
	 * @param input the input
	 * @return the over all state
	 */
	public OverAllState input(Map<String, Object> input) {
		if (input == null) {
			return this;
		}

		if (CollectionUtils.isEmpty(input)) {
			return this;
		}

		Map<String, KeyStrategy> keyStrategies = keyStrategies();
		for (String key : input.keySet()) {
			var strategy = strategyOf(keyStrategies, keyStrategyRules, key);
			if (strategy != null) {
				applyUpdate(data, key, input, strategy);
			}
		}
		return this;
	}
	/**
	 * Add key and strategy over all state.
	 * @param key the key
	 * @param strategy the strategy
	 * @return the over all state
	 */
	public OverAllState registerKeyAndStrategy(String key, KeyStrategy strategy) {
		this.keyStrategies.put(key, strategy);
		return this;
	}

	/**
	 * Register key and strategy over all state.
	 * @param keyStrategies the key strategies
	 * @return the over all state
	 */
	public OverAllState registerKeyAndStrategy(Map<String, KeyStrategy> keyStrategies) {
		this.keyStrategies.putAll(keyStrategies);
		return this;
	}

	/**
	 * Register the rules that apply a strategy to the matching state keys.
	 * @param keyStrategyRules the rules to register
	 * @return the over all state
	 */
	public OverAllState registerKeyStrategyRules(List<KeyStrategyRule> keyStrategyRules) {
		this.keyStrategyRules = keyStrategyRules != null ? List.copyOf(keyStrategyRules) : KeyStrategyRule.NONE;
		return this;
	}

	/**
	 * Is contain strategy boolean.
	 * <p>
	 * A key is covered when a strategy is registered for it exactly, or when a rule
	 * registered for a pattern, a predicate, a suffix, a prefix or a substring matches
	 * it.
	 * </p>
	 * @param key the key
	 * @return the boolean
	 */
	public boolean containStrategy(String key) {
		return strategyOf(this.keyStrategies, this.keyStrategyRules, key) != null;
	}

	/**
	 * Resolves the strategy that applies to the given key.
	 * <p>
	 * An exactly registered key wins over a matching rule. When neither applies, the
	 * caller decides on the fallback, which is the replace strategy.
	 * </p>
	 * @param strategies the strategy map to resolve from
	 * @param rules the rules that apply to the matching state keys
	 * @param key the key to resolve
	 * @return the strategy that applies to the key, or null when none applies
	 */
	static KeyStrategy strategyOf(Map<String, KeyStrategy> strategies, List<KeyStrategyRule> rules, String key) {
		return KeyStrategyResolver.resolve(strategies, rules, key);
	}

	/**
	 * Update state map.
	 * @param partialState the partial state
	 * @return the map
	 */
	public Map<String, Object> updateState(Map<String, Object> partialState) {
		return updateStateInternal(partialState, false);
	}

	Message updateStateTrackingSequentialMessage(Map<String, Object> partialState) {
		this.lastSequentialMessage = null;
		updateStateInternal(partialState, true);
		return consumeLastSequentialMessage();
	}

	private Map<String, Object> updateStateInternal(Map<String, Object> partialState, boolean trackSequentialMessages) {
		Map<String, KeyStrategy> keyStrategies = keyStrategies();
		partialState.keySet().forEach(key -> {
			KeyStrategy strategy = strategyOf(keyStrategies, keyStrategyRules, key);
			// If no specific strategy is found, use the default REPLACE strategy
			if (strategy == null) {
				strategy = KeyStrategy.REPLACE;
			}
			if (trackSequentialMessages && "messages".equals(key)
					&& partialState.get(key) instanceof SequentialUpdates sequential) {
				this.lastSequentialMessage = applySequentialSteps(data, key, sequential, strategy, true);
			}
			else {
				applyUpdate(data, key, partialState, strategy);
			}
		});
		return data();
	}

	/**
	 * Updates the state using the provided partial state and key strategies.
	 * <p>
	 * This method applies the given key strategies to merge or replace values in the
	 * current state with those from the partial state. If a key is marked for removal
	 * using {@link #MARK_FOR_REMOVAL}, it will be removed from the state. Otherwise, the
	 * associated strategy is used to determine how the new value is combined with the
	 * existing one.
	 * @param partialState the partial state containing updates; must not be null
	 * @param keyStrategyMap the mapping of keys to strategies; can be null, in which case
	 * default REPLACE strategy is used
	 */
	public void updateStateWithKeyStrategies(Map<String, Object> partialState, Map<String, KeyStrategy> keyStrategyMap) {
		partialState.keySet().forEach(key -> {
			// Only use the supplied map. Send uses an empty map for task-local overrides.
			KeyStrategy strategy = keyStrategyMap != null ? keyStrategyMap.get(key) : null;
			// If no specific strategy is found, use the default REPLACE strategy
			if (strategy == null) {
				strategy = KeyStrategy.REPLACE;
			}
			applyUpdate(data, key, partialState, strategy);
		});
	}

	private static void applyUpdate(Map<String, Object> data, String key, Map<String, Object> updates,
			KeyStrategy strategy) {
		boolean replace = strategy.getClass() == ReplaceStrategy.class;
		if (replace && CheckpointStateValues.copyDeferredValue(data, updates, key)) {
			return;
		}
		Object value = updates.get(key);
		if (value == MARK_FOR_REMOVAL) {
			CheckpointStateValues.removeWithoutReading(data, key);
		}
		else if (value instanceof SequentialUpdates sequential) {
			applySequentialSteps(data, key, sequential, strategy, false);
		}
		else if (CheckpointStateValues.applyDelta(data, key, strategy, value)) {
			if (CheckpointStateValues.reducerValue(data, key) == MARK_FOR_REMOVAL) {
				CheckpointStateValues.removeWithoutReading(data, key);
			}
		}
		else {
			Object oldValue = replace ? null : CheckpointStateValues.reducerValue(data, key);
			Object updated = strategy.apply(oldValue, value);
			if (updated == MARK_FOR_REMOVAL) {
				CheckpointStateValues.removeWithoutReading(data, key);
			}
			else {
				CheckpointStateValues.putWithoutReading(data, key, updated);
			}
		}
	}

	/**
	 * Updates the internal state based on a schema-defined strategy.
	 * <p>
	 * This method first validates the input state, then updates the partial state
	 * according to the provided key strategies. The updated state is formed by merging
	 * the original state and the modified partial state, removing any null values in the
	 * process. The resulting entries are then used to update the internal data map.
	 * @param state the base state to update; must not be null
	 * @param partialState the partial state containing updates; may be null or empty
	 * @param keyStrategies the mapping of keys to update strategies; used to transform
	 * values
	 */
	public void updateStateBySchema(Map<String, Object> state, Map<String, Object> partialState,
			Map<String, KeyStrategy> keyStrategies) {
		updateState(updateState(state, partialState, keyStrategies));
	}

	/**
	 * Key verify boolean.
	 * @return the boolean
	 */
	protected boolean keyVerify() {
		return hasCommonKey(this.data, getKeyStrategies());
	}

	private Map<?, ?> getKeyStrategies() {
		return this.keyStrategies;
	}

	private boolean hasCommonKey(Map<?, ?> map1, Map<?, ?> map2) {
		Set<?> keys1 = map1.keySet();
		for (Object key : map2.keySet()) {
			if (keys1.contains(key)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Updates a state with the provided partial state. The merge function is used to
	 * merge the current state value with the new value.
	 * @param state the current state
	 * @param partialState the partial state to update from
	 * @return the updated state
	 * @throws NullPointerException if state is null
	 */
	public static Map<String, Object> updateState(Map<String, Object> state, Map<String, Object> partialState) {
		Objects.requireNonNull(state, "state cannot be null");
		if (partialState == null || partialState.isEmpty()) {
			return state;
		}

		Map<String, Object> result = copyData(state);
		for (Map.Entry<String, Object> entry : partialState.entrySet()) {
			if (entry.getValue() == MARK_FOR_REMOVAL) {
				CheckpointStateValues.removeWithoutReading(result, entry.getKey());
			} else {
				CheckpointStateValues.putWithoutReading(result, entry.getKey(), entry.getValue());
			}
		}
		return result;
	}

	/**
	 * Update state map.
	 * @param state the state
	 * @param partialState the partial state
	 * @param keyStrategies the key strategies
	 * @return the map
	 */
	public static Map<String, Object> updateState(Map<String, Object> state, Map<String, Object> partialState,
			Map<String, KeyStrategy> keyStrategies) {
		return updateState(state, partialState, keyStrategies, KeyStrategyRule.NONE);
	}

	/**
	 * Update state map.
	 * @param state the state
	 * @param partialState the partial state
	 * @param keyStrategies the key strategies
	 * @param keyStrategyRules the rules that apply to the matching state keys
	 * @return the map
	 */
	public static Map<String, Object> updateState(Map<String, Object> state, Map<String, Object> partialState,
			Map<String, KeyStrategy> keyStrategies, List<KeyStrategyRule> keyStrategyRules) {
		Objects.requireNonNull(state, "state cannot be null");
		if (partialState == null || partialState.isEmpty()) {
			return state;
		}

		if (CheckpointStateValues.tracksDeltas(state)) {
			var result = CheckpointStateValues.copy(state);
			for (String key : state.keySet()) {
				if (!CheckpointStateValues.isDeferred(state, key) && state.get(key) == null) {
					CheckpointStateValues.removeWithoutReading(result, key);
				}
			}
			for (String key : partialState.keySet()) {
				var strategy = strategyOf(keyStrategies, keyStrategyRules, key);
				applyUpdate(result, key, partialState, strategy == null ? KeyStrategy.REPLACE : strategy);
				if (!CheckpointStateValues.isDeferred(result, key) && result.get(key) == null) {
					CheckpointStateValues.removeWithoutReading(result, key);
				}
			}
			return result;
		}

		Map<String, Object> updatedPartialState = updatePartialStateFromSchema(state, partialState, keyStrategies,
				keyStrategyRules);
		if (state instanceof CheckpointStateValues) {
			var result = CheckpointStateValues.copy(state);
			for (String key : state.keySet()) {
				if (!CheckpointStateValues.isDeferred(state, key) && state.get(key) == null) {
					CheckpointStateValues.removeWithoutReading(result, key);
				}
			}
			updatedPartialState.forEach((key, value) -> {
				if (value == null) {
					CheckpointStateValues.removeWithoutReading(result, key);
				}
				else {
					CheckpointStateValues.putWithoutReading(result, key, value);
				}
			});
			return result;
		}

		return Stream.concat(state.entrySet().stream(), updatedPartialState.entrySet().stream())
			.collect(toMapRemovingNulls(Map.Entry::getKey, Map.Entry::getValue, (currentValue, newValue) -> newValue));
	}

	/**
	 * Updates the partial state from a schema using keyStrategyMap.
	 * @param state The current state as a map of key-value pairs.
	 * @param partialState The partial state to be updated.
	 * @param keyStrategies A map of channel names to their implementations.
	 * @return An updated version of the partial state after applying the schema and
	 * keyStrategyMap.
	 */
	private static Map<String, Object> updatePartialStateFromSchema(Map<String, Object> state,
			Map<String, Object> partialState, Map<String, KeyStrategy> keyStrategies,
			List<KeyStrategyRule> keyStrategyRules) {
		if (partialState == null || partialState.isEmpty()) {
			return partialState;
		}

		return partialState.entrySet().stream()
			.filter(entry -> !(entry.getValue() instanceof SequentialUpdates sequential
					&& sequential.updates().isEmpty()))
			.map(entry -> {
				if (entry.getValue() == MARK_FOR_REMOVAL) {
					return entryOf(entry.getKey(), null);
				}
				KeyStrategy channel = strategyOf(keyStrategies, keyStrategyRules, entry.getKey());

				// If no specific strategy is found, use the default REPLACE strategy
				if (channel == null) {
					channel = KeyStrategy.REPLACE;
				}

				Object oldValue = channel.getClass() == ReplaceStrategy.class ? null : state.get(entry.getKey());
				Object newValue = applyPartialValue(oldValue, entry.getValue(), channel);
				return entryOf(entry.getKey(), newValue == MARK_FOR_REMOVAL ? null : newValue);
			})
			.collect(toMapAllowingNulls(Map.Entry::getKey, Map.Entry::getValue));
	}

	Message consumeLastSequentialMessage() {
		Message result = this.lastSequentialMessage;
		this.lastSequentialMessage = null;
		return result;
	}

	record SequentialResult(Object value, Message lastEmittedMessage) {
	}

	private static final class OrderEntry {

		private final Message message;

		private final int emitOrder;

		private OrderEntry(Message message, int emitOrder) {
			this.message = message;
			this.emitOrder = emitOrder;
		}

		private Message message() {
			return this.message;
		}

		private int emitOrder() {
			return this.emitOrder;
		}

	}

	private static final class ObservedRemovals implements AppendStrategy.RemovalObserver {

		private static final class CallFrame {

			private final Set<OrderEntry> entries = Collections.newSetFromMap(new IdentityHashMap<>());

			private final List<Object> shadowElements;

			private final List<OrderEntry> shadowSlots;

			private boolean removeIdentifierEvaluated;

			private boolean messageIdEvaluated;

			private boolean distinctApplied;

			private boolean replaceApplied;

			private List<Object> resultSnapshot;

			private CallFrame(List<Object> shadowElements, List<OrderEntry> shadowSlots) {
				this.shadowElements = shadowElements;
				this.shadowSlots = shadowSlots;
			}

			private CallFrame branch() {
				CallFrame copy = new CallFrame(
						this.shadowElements != null ? new ArrayList<>(this.shadowElements) : null,
						this.shadowSlots != null ? new ArrayList<>(this.shadowSlots) : null);
				copy.entries.addAll(this.entries);
				copy.removeIdentifierEvaluated = this.removeIdentifierEvaluated;
				copy.messageIdEvaluated = this.messageIdEvaluated;
				copy.distinctApplied = this.distinctApplied;
				copy.replaceApplied = this.replaceApplied;
				return copy;
			}

			private CallFrame branchFor(List<?> actualOldList) {
				if (actualOldList == null || this.shadowElements == null) {
					return branch();
				}
				List<Object> alignedElements = new ArrayList<>(actualOldList.size());
				List<OrderEntry> alignedSlots = new ArrayList<>(actualOldList.size());
				Map<Object, Deque<OrderEntry>> survivingByIdentity = new IdentityHashMap<>();
				for (int i = 0; i < this.shadowElements.size(); i++) {
					OrderEntry slot = this.shadowSlots.get(i);
					if (slot != null) {
						survivingByIdentity.computeIfAbsent(this.shadowElements.get(i), k -> new ArrayDeque<>())
							.addLast(slot);
					}
				}
				for (Object item : actualOldList) {
					alignedElements.add(item);
					Deque<OrderEntry> q = survivingByIdentity.get(item);
					alignedSlots.add(q != null && !q.isEmpty() ? q.pollFirst() : null);
				}
				CallFrame copy = new CallFrame(alignedElements, alignedSlots);
				copy.entries.addAll(this.entries);
				copy.removeIdentifierEvaluated = this.removeIdentifierEvaluated;
				copy.messageIdEvaluated = this.messageIdEvaluated;
				copy.distinctApplied = this.distinctApplied;
				copy.replaceApplied = this.replaceApplied;
				return copy;
			}

			private void mergeFromNested(CallFrame nested) {
				this.entries.addAll(nested.entries);
				this.removeIdentifierEvaluated |= nested.removeIdentifierEvaluated;
				this.messageIdEvaluated |= nested.messageIdEvaluated;
				this.distinctApplied |= nested.distinctApplied;
				this.replaceApplied |= nested.replaceApplied;
			}

			private boolean isEmpty() {
				return this.entries.isEmpty() && !this.removeIdentifierEvaluated && !this.messageIdEvaluated
						&& !this.distinctApplied && !this.replaceApplied;
			}

			private void recordElementRemoved(Object element, int atIndex) {
				if (this.shadowElements == null) {
					return;
				}
				if (atIndex >= 0 && atIndex < this.shadowElements.size()
						&& this.shadowElements.get(atIndex) == element) {
					this.shadowElements.remove(atIndex);
					OrderEntry slot = this.shadowSlots.remove(atIndex);
					if (slot != null) {
						this.entries.add(slot);
					}
					return;
				}
				removeFirstMatchingMessageSlot(element);
			}

			private void removeFirstMatchingMessageSlot(Object element) {
				if (this.shadowSlots == null || !(element instanceof Message msg)) {
					return;
				}
				for (int i = 0; i < this.shadowSlots.size(); i++) {
					OrderEntry slot = this.shadowSlots.get(i);
					if (slot != null && slot.message() == msg) {
						this.shadowElements.remove(i);
						this.shadowSlots.remove(i);
						this.entries.add(slot);
						return;
					}
				}
			}

		}

		private final Object initialOldValue;

		private final List<OrderEntry> currentEntries;

		private final List<Object> initialShadowElements;

		private final List<OrderEntry> initialShadowSlots;

		private final Deque<CallFrame> callStack = new ArrayDeque<>();

		private final Map<Object, CallFrame> recordsByResult = new IdentityHashMap<>();

		private final List<CallFrame> completedFrames = new ArrayList<>();

		private ObservedRemovals(Object oldValue, List<OrderEntry> currentEntries) {
			this.initialOldValue = unwrapOptional(oldValue);
			this.currentEntries = currentEntries;
			if (this.initialOldValue instanceof List<?> oldList) {
				this.initialShadowElements = new ArrayList<>(oldList.size());
				this.initialShadowSlots = new ArrayList<>(oldList.size());
				int entryIdx = 0;
				for (Object item : oldList) {
					this.initialShadowElements.add(item);
					if (item instanceof Message && entryIdx < currentEntries.size()
							&& currentEntries.get(entryIdx).message() == item) {
						this.initialShadowSlots.add(currentEntries.get(entryIdx++));
					}
					else {
						this.initialShadowSlots.add(null);
						entryIdx += extractMessages(item).size();
					}
				}
			}
			else {
				this.initialShadowElements = null;
				this.initialShadowSlots = null;
			}
		}

		private static Object unwrapOptional(Object value) {
			Object current = value;
			while (current instanceof Optional<?> opt) {
				current = opt.orElse(null);
			}
			return current;
		}

		@Override
		public void onEnterApply(Object oldValue) {
			CallFrame parent = this.callStack.peekLast();
			if (parent != null) {
				this.callStack.addLast(new CallFrame(parent.shadowElements, parent.shadowSlots));
				return;
			}
			Object unwrapped = unwrapOptional(oldValue);
			CallFrame prior = committedFor(unwrapped);
			if (prior != null) {
				this.callStack
					.addLast(unwrapped instanceof List<?> oldList ? prior.branchFor(oldList) : prior.branch());
				return;
			}
			if (unwrapped == this.initialOldValue && this.initialShadowElements != null) {
				this.callStack.addLast(new CallFrame(new ArrayList<>(this.initialShadowElements),
						new ArrayList<>(this.initialShadowSlots)));
				return;
			}
			if (unwrapped instanceof List<?> oldList) {
				List<Object> elements = new ArrayList<>(oldList.size());
				List<OrderEntry> slots = new ArrayList<>(oldList.size());
				Map<Message, Deque<OrderEntry>> availableByIdentity = new IdentityHashMap<>();
				for (OrderEntry entry : this.currentEntries) {
					availableByIdentity.computeIfAbsent(entry.message(), k -> new ArrayDeque<>()).addLast(entry);
				}
				for (Object item : oldList) {
					elements.add(item);
					OrderEntry matched = null;
					if (item instanceof Message msg) {
						Deque<OrderEntry> q = availableByIdentity.get(msg);
						if (q != null && !q.isEmpty()) {
							matched = q.pollFirst();
						}
					}
					slots.add(matched);
				}
				this.callStack.addLast(new CallFrame(elements, slots));
				return;
			}
			this.callStack.addLast(new CallFrame(null, null));
		}

		@Override
		public void onExitApply(Object result) {
			CallFrame frame = this.callStack.pollLast();
			if (frame == null || result == null) {
				return;
			}
			CallFrame parent = this.callStack.peekLast();
			if (parent != null) {
				parent.mergeFromNested(frame);
			}
			else if (!frame.isEmpty() || result != this.initialOldValue) {
				if (result instanceof List<?> resultList) {
					frame.resultSnapshot = new ArrayList<>(resultList);
				}
				this.recordsByResult.put(result, frame);
				this.completedFrames.add(frame);
			}
		}

		@Override
		public void onRemoveIdentifierEvaluated() {
			CallFrame frame = this.callStack.peekLast();
			if (frame != null) {
				frame.removeIdentifierEvaluated = true;
			}
		}

		@Override
		public void onElementRemoved(Object element, int atIndex) {
			CallFrame frame = this.callStack.peekLast();
			if (frame != null) {
				frame.recordElementRemoved(element, atIndex);
			}
		}

		@Override
		public void onMessageIdEvaluated() {
			CallFrame frame = this.callStack.peekLast();
			if (frame != null) {
				frame.messageIdEvaluated = true;
			}
		}

		@Override
		public void onMessageIdRemoved(Object element) {
			CallFrame frame = this.callStack.peekLast();
			if (frame != null) {
				frame.removeFirstMatchingMessageSlot(element);
			}
		}

		@Override
		public void onDistinctApplied() {
			CallFrame frame = this.callStack.peekLast();
			if (frame != null) {
				frame.distinctApplied = true;
			}
		}

		@Override
		public void onReplaceApplied() {
			CallFrame frame = this.callStack.peekLast();
			if (frame != null) {
				frame.replaceApplied = true;
			}
		}

		private CallFrame committedFor(Object result) {
			Object unwrapped = unwrapOptional(result);
			if (unwrapped == null) {
				return null;
			}
			CallFrame exact = this.recordsByResult.get(unwrapped);
			if (exact != null || unwrapped == this.initialOldValue || !(unwrapped instanceof List<?> resultList)) {
				return exact;
			}
			for (int i = this.completedFrames.size() - 1; i >= 0; i--) {
				CallFrame candidate = this.completedFrames.get(i);
				if (candidate.resultSnapshot != null && sameObjectSequence(resultList, candidate.resultSnapshot)) {
					return candidate;
				}
			}
			if (this.initialShadowElements != null && sameObjectSequence(resultList, this.initialShadowElements)) {
				return null;
			}
			for (int i = this.completedFrames.size() - 1; i >= 0; i--) {
				CallFrame candidate = this.completedFrames.get(i);
				if (matchesSupersetTransform(resultList, candidate, true)) {
					return candidate;
				}
			}
			for (int i = this.completedFrames.size() - 1; i >= 0; i--) {
				CallFrame candidate = this.completedFrames.get(i);
				if (matchesSupersetTransform(resultList, candidate, false)) {
					return candidate;
				}
			}
			for (int i = this.completedFrames.size() - 1; i >= 0; i--) {
				CallFrame candidate = this.completedFrames.get(i);
				if (matchesWindowedTransform(resultList, candidate, true)) {
					return candidate;
				}
			}
			for (int i = this.completedFrames.size() - 1; i >= 0; i--) {
				CallFrame candidate = this.completedFrames.get(i);
				if (matchesWindowedTransform(resultList, candidate, false)) {
					return candidate;
				}
			}
			return null;
		}

		private boolean matchesSupersetTransform(List<?> resultList, CallFrame candidate, boolean requireOrder) {
			List<Object> snapshot = candidate.resultSnapshot;
			if (snapshot == null || snapshot.size() > resultList.size()
					|| (snapshot.isEmpty() && candidate.isEmpty())) {
				return false;
			}
			if (contradictsObservations(resultList, candidate, snapshot)) {
				return false;
			}
			if (requireOrder) {
				return isOrderedIdentitySubsequence(snapshot, resultList);
			}
			return isIdentityMultisetSubset(countObjectsByIdentity(snapshot), countObjectsByIdentity(resultList));
		}

		private boolean matchesWindowedTransform(List<?> resultList, CallFrame candidate, boolean requireOrder) {
			List<Object> snapshot = candidate.resultSnapshot;
			if (snapshot == null || snapshot.isEmpty() || resultList.isEmpty()) {
				return false;
			}
			if (contradictsObservations(resultList, candidate, snapshot)) {
				return false;
			}
			Map<Object, Integer> snapshotCounts = countObjectsByIdentity(snapshot);
			Map<Object, Integer> resultCounts = countObjectsByIdentity(resultList);
			if (requireOrder) {
				Map<Object, Integer> remainingInSnapshot = new IdentityHashMap<>(snapshotCounts);
				List<Object> projection = new ArrayList<>();
				for (Object item : resultList) {
					int left = remainingInSnapshot.getOrDefault(item, 0);
					if (left > 0) {
						remainingInSnapshot.put(item, left - 1);
						projection.add(item);
					}
				}
				if (projection.isEmpty() || !isOrderedIdentitySubsequence(projection, snapshot)) {
					return false;
				}
			}
			else if (!hasAnySharedIdentity(snapshotCounts, resultCounts)) {
				return false;
			}
			Map<Object, Integer> initialCounts = this.initialShadowElements != null
					? countObjectsByIdentity(this.initialShadowElements) : Map.of();
			boolean snapshotAddedAny = false;
			boolean resultCarriesAdded = false;
			for (Map.Entry<Object, Integer> entry : snapshotCounts.entrySet()) {
				int initCount = initialCounts.getOrDefault(entry.getKey(), 0);
				if (entry.getValue() > initCount) {
					snapshotAddedAny = true;
					if (resultCounts.getOrDefault(entry.getKey(), 0) > initCount) {
						resultCarriesAdded = true;
						break;
					}
				}
			}
			if (snapshotAddedAny) {
				return resultCarriesAdded;
			}
			return !candidate.entries.isEmpty() || candidate.distinctApplied || candidate.replaceApplied;
		}

		private boolean contradictsObservations(List<?> resultList, CallFrame candidate, List<Object> snapshot) {
			if (candidate.entries.isEmpty() && !candidate.distinctApplied && !candidate.replaceApplied) {
				return false;
			}
			Map<Object, Integer> snapshotCounts = countObjectsByIdentity(snapshot);
			Map<Object, Integer> resultCounts = countObjectsByIdentity(resultList);
			for (OrderEntry removed : candidate.entries) {
				Message msg = removed.message();
				if (resultCounts.getOrDefault(msg, 0) > snapshotCounts.getOrDefault(msg, 0)) {
					return true;
				}
			}
			if (candidate.replaceApplied && this.initialShadowElements != null) {
				Map<Object, Integer> initialCounts = countObjectsByIdentity(this.initialShadowElements);
				for (Map.Entry<Object, Integer> entry : initialCounts.entrySet()) {
					int snapCount = snapshotCounts.getOrDefault(entry.getKey(), 0);
					if (entry.getValue() > snapCount && resultCounts.getOrDefault(entry.getKey(), 0) > snapCount) {
						return true;
					}
				}
			}
			if (candidate.distinctApplied) {
				for (Map.Entry<Object, Integer> entry : snapshotCounts.entrySet()) {
					if (resultCounts.getOrDefault(entry.getKey(), 0) > entry.getValue()) {
						return true;
					}
				}
			}
			return false;
		}

		private static boolean isIdentityMultisetSubset(Map<Object, Integer> needleCounts,
				Map<Object, Integer> haystackCounts) {
			for (Map.Entry<Object, Integer> entry : needleCounts.entrySet()) {
				if (haystackCounts.getOrDefault(entry.getKey(), 0) < entry.getValue()) {
					return false;
				}
			}
			return true;
		}

		private static boolean hasAnySharedIdentity(Map<Object, Integer> leftCounts, Map<Object, Integer> rightCounts) {
			for (Object key : leftCounts.keySet()) {
				if (rightCounts.getOrDefault(key, 0) > 0) {
					return true;
				}
			}
			return false;
		}

		private static Map<Object, Integer> countObjectsByIdentity(List<?> list) {
			Map<Object, Integer> counts = new IdentityHashMap<>();
			for (Object item : list) {
				counts.put(item, counts.getOrDefault(item, 0) + 1);
			}
			return counts;
		}

		private static boolean isOrderedIdentitySubsequence(List<?> needle, List<?> haystack) {
			if (needle.size() > haystack.size()) {
				return false;
			}
			int needleIdx = 0;
			for (Object item : haystack) {
				if (needleIdx < needle.size() && item == needle.get(needleIdx)) {
					needleIdx++;
				}
			}
			return needleIdx == needle.size();
		}

		private static boolean sameObjectSequence(List<?> left, List<?> right) {
			if (left.size() != right.size()) {
				return false;
			}
			Iterator<?> leftIt = left.iterator();
			Iterator<?> rightIt = right.iterator();
			while (leftIt.hasNext()) {
				if (leftIt.next() != rightIt.next()) {
					return false;
				}
			}
			return true;
		}

	}

	static Object applyPartialValue(Object currentValue, Object partialValue, KeyStrategy strategy) {
		if (partialValue instanceof SequentialUpdates sequential) {
			Object acc = currentValue;
			boolean removed = false;
			for (Object step : sequential.updates()) {
				if (step == MARK_FOR_REMOVAL) {
					acc = null;
					removed = true;
				}
				else {
					acc = strategy.apply(acc, step);
					if (acc == MARK_FOR_REMOVAL) {
						acc = null;
						removed = true;
					}
					else {
						removed = false;
					}
				}
			}
			return removed ? MARK_FOR_REMOVAL : acc;
		}
		return strategy.apply(currentValue, partialValue);
	}

	private static Message applySequentialSteps(Map<String, Object> data, String key, SequentialUpdates sequential,
			KeyStrategy strategy, boolean trackMessages) {
		boolean replace = isBuiltInReplaceStrategy(strategy);
		boolean firstSurvivingCandidate = trackMessages && isFirstSurvivingCandidateStrategy(strategy);
		boolean builtInAppendFamily = trackMessages && isBuiltInAppendFamily(strategy);
		List<OrderEntry> provenance = null;
		int nextOrder = 1;
		Object prevAcc = null;
		List<Message> beforeMessages = List.of();
		boolean provenanceInitialized = false;

		for (Object step : sequential.updates()) {
			if (trackMessages && !provenanceInitialized) {
				provenance = new ArrayList<>();
				if (step != MARK_FOR_REMOVAL) {
					prevAcc = CheckpointStateValues.reducerValue(data, key);
					beforeMessages = extractMessages(prevAcc);
					for (Message initial : beforeMessages) {
						provenance.add(new OrderEntry(initial, 0));
					}
				}
				provenanceInitialized = true;
			}
			Object acc;
			boolean removed = false;
			ObservedRemovals observedRemovals = null;
			if (step == MARK_FOR_REMOVAL) {
				CheckpointStateValues.removeWithoutReading(data, key);
				acc = null;
				removed = true;
			}
			else {
				if (trackMessages) {
					observedRemovals = new ObservedRemovals(prevAcc, provenance);
				}
				try (AppendStrategy.ObservationScope ignored = trackMessages
						? AppendStrategy.observeRemovals(observedRemovals) : null) {
					if (CheckpointStateValues.applyDelta(data, key, strategy, step)) {
						acc = CheckpointStateValues.reducerValue(data, key);
						if (acc == MARK_FOR_REMOVAL) {
							CheckpointStateValues.removeWithoutReading(data, key);
							acc = null;
							removed = true;
						}
					}
					else {
						Object oldValue = trackMessages ? prevAcc
								: (replace ? null : CheckpointStateValues.reducerValue(data, key));
						Object updated = strategy.apply(oldValue, step);
						if (updated == MARK_FOR_REMOVAL) {
							CheckpointStateValues.removeWithoutReading(data, key);
							acc = null;
							removed = true;
						}
						else {
							CheckpointStateValues.putWithoutReading(data, key, updated);
							acc = updated;
						}
					}
				}
			}
			if (trackMessages) {
				List<Message> afterMessages = removed ? List.of() : extractMessages(acc);
				ObservedRemovals.CallFrame committedObservation = (!removed && observedRemovals != null)
						? observedRemovals.committedFor(acc)
						: null;
				boolean directReplaceStep = !removed && (replace || (acc != prevAcc && (acc == step
						|| (step instanceof ReplaceAllWith<?> replaceStep && acc == replaceStep.newValues()))));
				nextOrder = updateProvenance(provenance, beforeMessages, afterMessages, step, acc != prevAcc,
						firstSurvivingCandidate, builtInAppendFamily, committedObservation, directReplaceStep,
						nextOrder);
				prevAcc = acc;
				beforeMessages = afterMessages;
			}
		}

		if (!trackMessages || provenance == null) {
			return null;
		}
		return latestEmittedMessage(provenance);
	}

	private static boolean isFirstSurvivingCandidateStrategy(KeyStrategy strategy) {
		return strategy instanceof AppendStrategy append && !(strategy instanceof MessageIdStrategy)
				&& !append.allowsDuplicates();
	}

	private static boolean isBuiltInReplaceStrategy(KeyStrategy strategy) {
		return strategy != null && (strategy == KeyStrategy.REPLACE || strategy.getClass() == ReplaceStrategy.class);
	}

	private static boolean isBuiltInAppendFamily(KeyStrategy strategy) {
		return strategy != null
				&& (strategy.getClass() == AppendStrategy.class || strategy.getClass() == MessageIdStrategy.class);
	}

	private static Message latestEmittedMessage(List<OrderEntry> provenance) {
		Message lastMessage = null;
		int bestOrder = 0;
		for (OrderEntry entry : provenance) {
			if (entry.emitOrder() >= bestOrder && entry.emitOrder() > 0) {
				bestOrder = entry.emitOrder();
				lastMessage = entry.message();
			}
		}
		return lastMessage;
	}

	static SequentialResult applySequentialUpdates(Object currentValue, SequentialUpdates sequential,
			KeyStrategy strategy) {
		Object acc = currentValue;
		boolean removed = false;
		List<OrderEntry> provenance = new ArrayList<>();
		for (Message initial : extractMessages(acc)) {
			provenance.add(new OrderEntry(initial, 0));
		}
		int nextOrder = 1;
		boolean builtInReplaceStrategy = isBuiltInReplaceStrategy(strategy);
		boolean firstSurvivingCandidate = isFirstSurvivingCandidateStrategy(strategy);
		boolean builtInAppendFamily = isBuiltInAppendFamily(strategy);
		for (Object step : sequential.updates()) {
			Object prevAcc = acc;
			List<Message> beforeMessages = extractMessages(acc);
			ObservedRemovals observedRemovals = null;
			if (step == MARK_FOR_REMOVAL) {
				acc = null;
				removed = true;
			}
			else {
				observedRemovals = new ObservedRemovals(prevAcc, provenance);
				try (AppendStrategy.ObservationScope ignored = AppendStrategy.observeRemovals(observedRemovals)) {
					acc = strategy.apply(acc, step);
				}
				if (acc == MARK_FOR_REMOVAL) {
					acc = null;
					removed = true;
				}
				else {
					removed = false;
				}
			}
			List<Message> afterMessages = removed ? List.of() : extractMessages(acc);
			ObservedRemovals.CallFrame committedObservation = (!removed && observedRemovals != null)
					? observedRemovals.committedFor(acc)
					: null;
			boolean directReplaceStep = !removed && (builtInReplaceStrategy || (acc != prevAcc && (acc == step
					|| (step instanceof ReplaceAllWith<?> replaceStep && acc == replaceStep.newValues()))));
			nextOrder = updateProvenance(provenance, beforeMessages, afterMessages, step, acc != prevAcc,
					firstSurvivingCandidate, builtInAppendFamily, committedObservation, directReplaceStep, nextOrder);
		}
		return new SequentialResult(removed ? MARK_FOR_REMOVAL : acc, latestEmittedMessage(provenance));
	}

	private static int updateProvenance(List<OrderEntry> currentEntries, List<Message> before, List<Message> after,
			Object step, boolean stateReferenceChanged, boolean firstSurvivingCandidate,
			boolean authoritativeObservation, ObservedRemovals.CallFrame committedObservation,
			boolean directReplaceStep, int nextOrder) {
		if (after.isEmpty() || step == MARK_FOR_REMOVAL) {
			currentEntries.clear();
			return nextOrder;
		}
		Map<Message, Integer> beforeCounts = countMessages(before);
		Map<Message, Integer> afterCounts = countMessages(after);
		boolean acceptedReplacement = directReplaceStep
				|| (committedObservation != null && committedObservation.replaceApplied);
		if (step instanceof ReplaceAllWith<?> || acceptedReplacement) {
			List<Message> stepMessages = step instanceof ReplaceAllWith<?> replace
					? extractMessages(replace.newValues())
					: extractMessages(step);
			if (after.equals(before) && sameIdentityOrder(before, after) && !acceptedReplacement) {
				return nextOrder;
			}
			OrderEntry[] untouchedAfter = null;
			boolean[] activeAfter = new boolean[after.size()];
			if (acceptedReplacement) {
				Arrays.fill(activeAfter, true);
			}
			else {
				untouchedAfter = new OrderEntry[after.size()];
				Map<Message, Deque<OrderEntry>> beforeEntriesByIdentity = new IdentityHashMap<>();
				for (OrderEntry entry : currentEntries) {
					beforeEntriesByIdentity.computeIfAbsent(entry.message(), k -> new ArrayDeque<>()).addLast(entry);
				}
				for (int j = 0; j < after.size(); j++) {
					Deque<OrderEntry> entries = beforeEntriesByIdentity.get(after.get(j));
					if (entries != null && !entries.isEmpty()) {
						untouchedAfter[j] = entries.pollFirst();
					}
					else {
						activeAfter[j] = true;
					}
				}
			}
			boolean strictSubsetOfBefore = afterCounts.entrySet().stream()
				.allMatch(e -> e.getValue() <= beforeCounts.getOrDefault(e.getKey(), 0));
			boolean distinctObserved = committedObservation != null && committedObservation.distinctApplied;
			int[] matchedAfterIdxForStep = matchStepCandidates(stepMessages, after, activeAfter, null,
					distinctObserved);
			boolean[] isExactMatchedAfter = new boolean[after.size()];
			int unmatchedStepSlots = 0;
			for (int found : matchedAfterIdxForStep) {
				if (found >= 0) {
					isExactMatchedAfter[found] = true;
				}
				else {
					unmatchedStepSlots++;
				}
			}
			boolean[] isActiveResidual = new boolean[after.size()];
			if (!acceptedReplacement) {
				for (int j = 0; j < after.size(); j++) {
					if (activeAfter[j] && !isExactMatchedAfter[j]) {
						isActiveResidual[j] = true;
					}
				}
			}
			else {
				Map<Message, Integer> remainingBeforeById = countByIdentity(before);
				Map<Message, Integer> baseline = new HashMap<>(beforeCounts);
				for (int j = 0; j < after.size(); j++) {
					if (isExactMatchedAfter[j]) {
						continue;
					}
					Message committed = after.get(j);
					int refLeft = remainingBeforeById.getOrDefault(committed, 0);
					if (refLeft > 0) {
						remainingBeforeById.put(committed, refLeft - 1);
					}
					else {
						isActiveResidual[j] = true;
						baseline.put(committed, baseline.getOrDefault(committed, 0) + 1);
						if (unmatchedStepSlots > 0) {
							unmatchedStepSlots--;
						}
						continue;
					}
					if (!strictSubsetOfBefore) {
						int delta = afterCounts.getOrDefault(committed, 0) - baseline.getOrDefault(committed, 0);
						if (delta > 0) {
							isActiveResidual[j] = true;
							baseline.put(committed, baseline.getOrDefault(committed, 0) + 1);
							if (unmatchedStepSlots > 0) {
								unmatchedStepSlots--;
							}
						}
						else if (unmatchedStepSlots > 0 && stepMessages.size() == after.size()) {
							isActiveResidual[j] = true;
							unmatchedStepSlots--;
						}
					}
				}
			}
			return assignStepAndResidualOrders(currentEntries, untouchedAfter, stepMessages, after,
					matchedAfterIdxForStep, isActiveResidual, nextOrder, true);
		}

		if (after.equals(before) && !stateReferenceChanged && sameIdentityOrder(before, after)) {
			return nextOrder;
		}

		Map<Message, Deque<OrderEntry>> provenance = new HashMap<>();
		for (OrderEntry entry : currentEntries) {
			provenance.computeIfAbsent(entry.message(), k -> new ArrayDeque<>()).addLast(entry);
		}

		List<Message> stepMessages = extractMessages(step);
		boolean stepHasRemoval = containsRemovalDirective(step);

		// 0. Evict exact entries observed removed by the committed AppendStrategy / MessageIdStrategy call
		Map<Message, Integer> observedEvictedByValue = committedObservation != null
				? evictObservedEntries(provenance, committedObservation.entries)
				: Map.of();
		Map<Message, Integer> removedFromBefore;
		if (authoritativeObservation) {
			removedFromBefore = Map.of();
		}
		else {
			boolean removeIdentifierObserved = committedObservation != null
					&& committedObservation.removeIdentifierEvaluated;
			boolean messageIdObserved = committedObservation != null && committedObservation.messageIdEvaluated;
			removedFromBefore = stepHasRemoval
					? resolveCustomRemovedFromBefore(step, before, after, stepMessages, beforeCounts, afterCounts,
							!removeIdentifierObserved, !messageIdObserved)
					: new HashMap<>();
		}

		// 1. Evict removed/dead occurrences while preserving surviving references and distinct-append winners
		boolean effectiveFirstSurviving = firstSurvivingCandidate
				|| (committedObservation != null && committedObservation.distinctApplied);
		Map<Message, Integer> nonObservedEvictedByValue = new HashMap<>();
		evictNonSurvivingIdentityEntries(provenance, after, removedFromBefore, effectiveFirstSurviving,
				nonObservedEvictedByValue);

		// 2. Attribute step candidates and non-reset residuals while preserving committed relative order
		Map<Message, Integer> replacedRemovals = subtractEvictedRemovals(removedFromBefore, nonObservedEvictedByValue);
		Map<Message, Integer> neededByValue = new HashMap<>();
		Map<Message, Integer> refreshableByIdentity = new IdentityHashMap<>();
		Set<Message> attributedStepIdentities = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Message candidate : stepMessages) {
			int targetCount = afterCounts.getOrDefault(candidate, 0);
			Deque<OrderEntry> queue = provenance.get(candidate);
			int untouchedCount = queue == null ? 0 : queue.size();
			int alreadyNeeded = neededByValue.getOrDefault(candidate, 0);
			if (untouchedCount + alreadyNeeded < targetCount) {
				neededByValue.put(candidate, alreadyNeeded + 1);
				attributedStepIdentities.add(candidate);
			}
			else if (targetCount > 0 && queue != null && !queue.isEmpty()) {
				int rem = replacedRemovals.getOrDefault(candidate, 0);
				if (rem > 0) {
					pollMatchingOrFirst(queue, candidate);
					if (queue.isEmpty()) {
						provenance.remove(candidate);
					}
					replacedRemovals.put(candidate, rem - 1);
					neededByValue.put(candidate, alreadyNeeded + 1);
					attributedStepIdentities.add(candidate);
				}
				else if (!effectiveFirstSurviving) {
					refreshableByIdentity.merge(candidate, 1, Integer::sum);
				}
			}
		}
		if (!effectiveFirstSurviving && !refreshableByIdentity.isEmpty()) {
			refreshOrderChangedCandidates(before, after, stepMessages, provenance, refreshableByIdentity, neededByValue,
					attributedStepIdentities);
		}
		if (after.equals(before) && observedEvictedByValue.isEmpty() && nonObservedEvictedByValue.isEmpty()
				&& neededByValue.isEmpty() && sameIdentityOrder(before, after)) {
			return nextOrder;
		}

		// 3. Mark untouched slots by exact OrderEntry and rebuild ordered provenance entries
		OrderEntry[] untouchedAfter = markUntouchedAfter(currentEntries, provenance, after);
		boolean[] isActiveAfter = new boolean[after.size()];
		for (int j = 0; j < after.size(); j++) {
			isActiveAfter[j] = untouchedAfter[j] == null;
		}
		int[] matchedAfterIdxForStep = matchStepCandidates(stepMessages, after, isActiveAfter, neededByValue,
				effectiveFirstSurviving);
		boolean[] isExactMatchedAfter = new boolean[after.size()];
		for (int found : matchedAfterIdxForStep) {
			if (found >= 0) {
				isExactMatchedAfter[found] = true;
			}
		}
		boolean[] isActiveResidual = new boolean[after.size()];
		for (int j = 0; j < after.size(); j++) {
			isActiveResidual[j] = untouchedAfter[j] == null && !isExactMatchedAfter[j];
		}
		return assignStepAndResidualOrders(currentEntries, untouchedAfter, stepMessages, after, matchedAfterIdxForStep,
				isActiveResidual, nextOrder, false);
	}

	private static Map<Message, Integer> evictObservedEntries(Map<Message, Deque<OrderEntry>> provenance,
			Set<OrderEntry> observedRemovedEntries) {
		if (provenance.isEmpty() || observedRemovedEntries.isEmpty()) {
			return new HashMap<>();
		}
		Map<Message, Integer> evictedByValue = new HashMap<>();
		var iter = provenance.entrySet().iterator();
		while (iter.hasNext()) {
			var entry = iter.next();
			Deque<OrderEntry> queue = entry.getValue();
			int removedCount = 0;
			var qIter = queue.iterator();
			while (qIter.hasNext()) {
				if (observedRemovedEntries.contains(qIter.next())) {
					qIter.remove();
					removedCount++;
				}
			}
			if (removedCount > 0) {
				evictedByValue.put(entry.getKey(), removedCount);
			}
			if (queue.isEmpty()) {
				iter.remove();
			}
		}
		return evictedByValue;
	}

	private static void pollMatchingOrFirst(Deque<OrderEntry> queue, Message candidate) {
		if (queue.size() <= 1) {
			queue.pollFirst();
			return;
		}
		var iter = queue.iterator();
		while (iter.hasNext()) {
			if (iter.next().message() == candidate) {
				iter.remove();
				return;
			}
		}
		queue.pollFirst();
	}

	private static boolean sameIdentityOrder(List<Message> before, List<Message> after) {
		if (before.size() != after.size()) {
			return false;
		}
		for (int i = 0; i < before.size(); i++) {
			if (before.get(i) != after.get(i)) {
				return false;
			}
		}
		return true;
	}

	private static void evictNonSurvivingIdentityEntries(Map<Message, Deque<OrderEntry>> provenance,
			List<Message> after, Map<Message, Integer> removedFromBefore, boolean firstSurvivingCandidate,
			Map<Message, Integer> evictedByValue) {
		if (provenance.isEmpty()) {
			return;
		}
		Map<Message, Integer> afterIdCounts = countByIdentity(after);
		var iter = provenance.entrySet().iterator();
		while (iter.hasNext()) {
			var entry = iter.next();
			Message valueKey = entry.getKey();
			Deque<OrderEntry> queue = entry.getValue();
			Map<Message, Integer> queueIdCounts = new IdentityHashMap<>();
			for (OrderEntry item : queue) {
				queueIdCounts.merge(item.message(), 1, Integer::sum);
			}
			int excessTotal = 0;
			for (Map.Entry<Message, Integer> idEntry : queueIdCounts.entrySet()) {
				int excess = idEntry.getValue() - afterIdCounts.getOrDefault(idEntry.getKey(), 0);
				if (excess > 0) {
					excessTotal += excess;
				}
			}
			if (excessTotal == 0) {
				continue;
			}
			evictedByValue.merge(valueKey, excessTotal, Integer::sum);
			List<OrderEntry> entries = new ArrayList<>(queue);
			boolean[] evicted = new boolean[entries.size()];
			int frontBudget = Math.min(excessTotal, removedFromBefore.getOrDefault(valueKey, 0));
			for (int i = 0; i < entries.size() && frontBudget > 0; i++) {
				Message ref = entries.get(i).message();
				int remaining = queueIdCounts.getOrDefault(ref, 0);
				if (remaining > afterIdCounts.getOrDefault(ref, 0)) {
					evicted[i] = true;
					queueIdCounts.put(ref, remaining - 1);
					frontBudget--;
				}
			}
			int start = firstSurvivingCandidate ? entries.size() - 1 : 0;
			int end = firstSurvivingCandidate ? -1 : entries.size();
			int delta = firstSurvivingCandidate ? -1 : 1;
			for (int i = start; i != end; i += delta) {
				if (evicted[i]) {
					continue;
				}
				Message ref = entries.get(i).message();
				int remaining = queueIdCounts.getOrDefault(ref, 0);
				if (remaining > afterIdCounts.getOrDefault(ref, 0)) {
					evicted[i] = true;
					queueIdCounts.put(ref, remaining - 1);
				}
			}
			queue.clear();
			for (int i = 0; i < entries.size(); i++) {
				if (!evicted[i]) {
					queue.addLast(entries.get(i));
				}
			}
			if (queue.isEmpty()) {
				iter.remove();
			}
		}
	}

	private static OrderEntry[] markUntouchedAfter(List<OrderEntry> currentEntries,
			Map<Message, Deque<OrderEntry>> provenance, List<Message> after) {
		OrderEntry[] untouchedAfter = new OrderEntry[after.size()];
		if (provenance.isEmpty() || after.isEmpty()) {
			return untouchedAfter;
		}
		Set<OrderEntry> surviving = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Deque<OrderEntry> queue : provenance.values()) {
			surviving.addAll(queue);
		}
		Map<Message, Deque<OrderEntry>> untouchedByIdentity = new IdentityHashMap<>();
		for (OrderEntry entry : currentEntries) {
			if (surviving.contains(entry)) {
				untouchedByIdentity.computeIfAbsent(entry.message(), k -> new ArrayDeque<>()).addLast(entry);
			}
		}
		for (int j = 0; j < after.size(); j++) {
			Deque<OrderEntry> entries = untouchedByIdentity.get(after.get(j));
			if (entries != null && !entries.isEmpty()) {
				untouchedAfter[j] = entries.pollFirst();
			}
		}
		return untouchedAfter;
	}

	private static int[] matchStepCandidates(List<Message> stepMessages, List<Message> after, boolean[] isActiveAfter,
			Map<Message, Integer> neededByValue, boolean firstSurvivingCandidate) {
		int[] matchedAfterIdxForStep = new int[stepMessages.size()];
		Arrays.fill(matchedAfterIdxForStep, -1);
		if (stepMessages.isEmpty() || after.isEmpty()) {
			return matchedAfterIdxForStep;
		}
		Map<Message, Integer> remainingBudget = neededByValue == null ? null : new HashMap<>(neededByValue);
		Map<Message, Deque<Integer>> activeByIdentity = new IdentityHashMap<>();
		for (int j = 0; j < after.size(); j++) {
			if (isActiveAfter[j]) {
				activeByIdentity.computeIfAbsent(after.get(j), k -> new ArrayDeque<>()).addLast(j);
			}
		}
		int start = firstSurvivingCandidate ? 0 : stepMessages.size() - 1;
		int end = firstSurvivingCandidate ? stepMessages.size() : -1;
		int delta = firstSurvivingCandidate ? 1 : -1;
		boolean[] usedAfter = new boolean[after.size()];
		for (int s = start; s != end; s += delta) {
			Message candidate = stepMessages.get(s);
			if (remainingBudget != null && remainingBudget.getOrDefault(candidate, 0) <= 0) {
				continue;
			}
			Deque<Integer> slots = activeByIdentity.get(candidate);
			if (slots != null && !slots.isEmpty()) {
				int found = firstSurvivingCandidate ? slots.pollFirst() : slots.pollLast();
				matchedAfterIdxForStep[s] = found;
				usedAfter[found] = true;
				if (remainingBudget != null) {
					remainingBudget.put(candidate, remainingBudget.get(candidate) - 1);
				}
			}
		}
		Map<Message, Deque<Integer>> activeByValue = new HashMap<>();
		for (int j = 0; j < after.size(); j++) {
			if (isActiveAfter[j] && !usedAfter[j]) {
				activeByValue.computeIfAbsent(after.get(j), k -> new ArrayDeque<>()).addLast(j);
			}
		}
		for (int s = start; s != end; s += delta) {
			if (matchedAfterIdxForStep[s] >= 0) {
				continue;
			}
			Message candidate = stepMessages.get(s);
			if (remainingBudget != null && remainingBudget.getOrDefault(candidate, 0) <= 0) {
				continue;
			}
			Deque<Integer> slots = activeByValue.get(candidate);
			if (slots != null && !slots.isEmpty()) {
				int found = firstSurvivingCandidate ? slots.pollFirst() : slots.pollLast();
				matchedAfterIdxForStep[s] = found;
				usedAfter[found] = true;
				if (remainingBudget != null) {
					remainingBudget.put(candidate, remainingBudget.get(candidate) - 1);
				}
			}
		}
		return matchedAfterIdxForStep;
	}

	private static int assignStepAndResidualOrders(List<OrderEntry> currentEntries, OrderEntry[] untouchedAfter,
			List<Message> stepMessages, List<Message> after, int[] matchedAfterIdxForStep, boolean[] isActiveResidual,
			int nextOrder, boolean includeZeroEntries) {
		int[] assignedOrder = new int[after.size()];
		int residualCursor = 0;
		for (int s = 0; s < stepMessages.size(); s++) {
			int targetIdx = matchedAfterIdxForStep[s];
			if (targetIdx < 0) {
				continue;
			}
			while (residualCursor < targetIdx) {
				if (isActiveResidual[residualCursor] && assignedOrder[residualCursor] == 0) {
					assignedOrder[residualCursor] = nextOrder++;
				}
				residualCursor++;
			}
			assignedOrder[targetIdx] = nextOrder++;
		}
		while (residualCursor < after.size()) {
			if (isActiveResidual[residualCursor] && assignedOrder[residualCursor] == 0) {
				assignedOrder[residualCursor] = nextOrder++;
			}
			residualCursor++;
		}
		currentEntries.clear();
		for (int j = 0; j < after.size(); j++) {
			if (untouchedAfter != null && untouchedAfter[j] != null) {
				currentEntries.add(untouchedAfter[j]);
			}
			else if (assignedOrder[j] > 0) {
				currentEntries.add(new OrderEntry(after.get(j), assignedOrder[j]));
			}
			else if (includeZeroEntries) {
				currentEntries.add(new OrderEntry(after.get(j), 0));
			}
		}
		return nextOrder;
	}

	private static Map<Message, Integer> computeReplacedRemovals(Map<Message, Integer> beforeCounts,
			Map<Message, Integer> afterCounts, Map<Message, Integer> removedFromBefore) {
		if (removedFromBefore.isEmpty()) {
			return new HashMap<>();
		}
		Map<Message, Integer> replaced = new HashMap<>();
		for (Map.Entry<Message, Integer> entry : removedFromBefore.entrySet()) {
			Message msg = entry.getKey();
			int netEvicted = Math.max(0, beforeCounts.getOrDefault(msg, 0) - afterCounts.getOrDefault(msg, 0));
			int rep = Math.max(0, entry.getValue() - netEvicted);
			if (rep > 0) {
				replaced.put(msg, rep);
			}
		}
		return replaced;
	}

	private static Map<Message, Integer> subtractEvictedRemovals(Map<Message, Integer> removedFromBefore,
			Map<Message, Integer> evictedByValue) {
		if (removedFromBefore.isEmpty()) {
			return new HashMap<>();
		}
		Map<Message, Integer> remaining = new HashMap<>();
		for (Map.Entry<Message, Integer> entry : removedFromBefore.entrySet()) {
			int rem = entry.getValue() - evictedByValue.getOrDefault(entry.getKey(), 0);
			if (rem > 0) {
				remaining.put(entry.getKey(), rem);
			}
		}
		return remaining;
	}

	private static List<Message> stripRemovedFromBefore(List<Message> before, Map<Message, Integer> beforeCounts,
			Map<Message, Integer> afterCounts, Map<Message, Integer> replacedRemovals) {
		Map<Message, Integer> toDrop = new HashMap<>();
		for (Map.Entry<Message, Integer> entry : beforeCounts.entrySet()) {
			Message msg = entry.getKey();
			int drop = Math.max(0, entry.getValue() - afterCounts.getOrDefault(msg, 0))
					+ replacedRemovals.getOrDefault(msg, 0);
			if (drop > 0) {
				toDrop.put(msg, Math.min(entry.getValue(), drop));
			}
		}
		if (toDrop.isEmpty()) {
			return before;
		}
		List<Message> retained = new ArrayList<>(before.size());
		for (Message msg : before) {
			int drop = toDrop.getOrDefault(msg, 0);
			if (drop > 0) {
				toDrop.put(msg, drop - 1);
			}
			else {
				retained.add(msg);
			}
		}
		return retained;
	}

	private static void refreshOrderChangedCandidates(List<Message> before, List<Message> after,
			List<Message> stepMessages, Map<Message, Deque<OrderEntry>> provenance,
			Map<Message, Integer> refreshableByIdentity, Map<Message, Integer> neededByValue,
			Set<Message> attributedStepIdentities) {
		Set<Message> stepIdentities = Collections.newSetFromMap(new IdentityHashMap<>());
		stepIdentities.addAll(stepMessages);

		// Phase 1: refresh candidates whose order inverted relative to surviving non-step anchors
		Map<Message, Integer> nonStepAnchors = collectSurvivingIdentities(provenance, stepIdentities);
		if (!nonStepAnchors.isEmpty()) {
			for (Map.Entry<Message, Integer> candEntry : new ArrayList<>(refreshableByIdentity.entrySet())) {
				Message candidate = candEntry.getKey();
				int slotsLeft = candEntry.getValue();
				Deque<OrderEntry> queue = provenance.get(candidate);
				while (slotsLeft > 0 && queue != null && !queue.isEmpty() && countCandidateOrderInversions(candidate,
						before, after, queue, nonStepAnchors, Set.of()) > 0) {
					pollMatchingOrFirst(queue, candidate);
					if (queue.isEmpty()) {
						provenance.remove(candidate);
						queue = null;
					}
					neededByValue.merge(candidate, 1, Integer::sum);
					attributedStepIdentities.add(candidate);
					slotsLeft--;
				}
				if (slotsLeft <= 0) {
					refreshableByIdentity.remove(candidate);
				}
				else {
					refreshableByIdentity.put(candidate, slotsLeft);
				}
			}
		}

		if (refreshableByIdentity.isEmpty()) {
			return;
		}

		// Phase 2: resolve remaining candidate-vs-candidate inversions; refresh strictly dominant movers first,
		// or all tied mutually-inverted candidates together so step-ordered provenance is preserved for every one.
		while (!refreshableByIdentity.isEmpty()) {
			Map<Message, Integer> survivingByIdentity = collectSurvivingIdentities(provenance, Set.of());
			List<Message> bestCandidates = new ArrayList<>();
			int bestInversions = 0;
			for (Map.Entry<Message, Integer> candEntry : refreshableByIdentity.entrySet()) {
				if (candEntry.getValue() <= 0) {
					continue;
				}
				Message candidate = candEntry.getKey();
				Deque<OrderEntry> queue = provenance.get(candidate);
				if (queue == null || queue.isEmpty()) {
					continue;
				}
				int inversions = countCandidateOrderInversions(candidate, before, after, queue, survivingByIdentity,
						attributedStepIdentities);
				if (inversions <= 0) {
					continue;
				}
				if (inversions > bestInversions) {
					bestInversions = inversions;
					bestCandidates.clear();
					bestCandidates.add(candidate);
				}
				else if (inversions == bestInversions) {
					bestCandidates.add(candidate);
				}
			}
			if (bestCandidates.isEmpty()) {
				break;
			}
			for (Message bestCandidate : bestCandidates) {
				Deque<OrderEntry> queue = provenance.get(bestCandidate);
				if (queue == null || queue.isEmpty()) {
					continue;
				}
				pollMatchingOrFirst(queue, bestCandidate);
				if (queue.isEmpty()) {
					provenance.remove(bestCandidate);
				}
				neededByValue.merge(bestCandidate, 1, Integer::sum);
				attributedStepIdentities.add(bestCandidate);
				int left = refreshableByIdentity.get(bestCandidate) - 1;
				if (left <= 0) {
					refreshableByIdentity.remove(bestCandidate);
				}
				else {
					refreshableByIdentity.put(bestCandidate, left);
				}
			}
		}
	}

	private static Map<Message, Integer> collectSurvivingIdentities(Map<Message, Deque<OrderEntry>> provenance,
			Set<Message> excludedIdentities) {
		if (provenance.isEmpty()) {
			return Map.of();
		}
		Map<Message, Integer> survivingByIdentity = new IdentityHashMap<>();
		for (Deque<OrderEntry> queue : provenance.values()) {
			for (OrderEntry item : queue) {
				Message msg = item.message();
				if (!excludedIdentities.contains(msg)) {
					survivingByIdentity.merge(msg, 1, Integer::sum);
				}
			}
		}
		return survivingByIdentity;
	}

	private static int countCandidateOrderInversions(Message candidate, List<Message> before, List<Message> after,
			Deque<OrderEntry> candidateQueue, Map<Message, Integer> anchorsByIdentity, Set<Message> excludedAnchors) {
		int requiredCandidate = 0;
		for (OrderEntry entry : candidateQueue) {
			if (entry.message() == candidate) {
				requiredCandidate++;
			}
		}
		if (requiredCandidate == 0 || anchorsByIdentity.isEmpty()) {
			return 0;
		}
		boolean hasEligibleAnchor = false;
		for (Message anchor : anchorsByIdentity.keySet()) {
			if (anchor != candidate && !excludedAnchors.contains(anchor)) {
				hasEligibleAnchor = true;
				break;
			}
		}
		if (!hasEligibleAnchor) {
			return 0;
		}
		int bCandCount = 0;
		for (Message msg : before) {
			if (msg == candidate) {
				bCandCount++;
			}
		}
		int aCandCount = 0;
		for (Message msg : after) {
			if (msg == candidate) {
				aCandCount++;
			}
		}
		if (bCandCount < requiredCandidate || aCandCount < requiredCandidate) {
			return 0;
		}
		int beforeGapLen = bCandCount + 1;
		Map<Message, int[]> beforeGaps = new IdentityHashMap<>();
		int bSlot = 0;
		for (Message msg : before) {
			if (msg == candidate) {
				bSlot++;
			}
			else if (anchorsByIdentity.containsKey(msg) && !excludedAnchors.contains(msg)) {
				beforeGaps.computeIfAbsent(msg, k -> new int[beforeGapLen])[bSlot]++;
			}
		}
		int afterGapLen = aCandCount + 1;
		Map<Message, int[]> afterGaps = new IdentityHashMap<>();
		int aSlot = 0;
		for (Message msg : after) {
			if (msg == candidate) {
				aSlot++;
			}
			else if (anchorsByIdentity.containsKey(msg) && !excludedAnchors.contains(msg)) {
				afterGaps.computeIfAbsent(msg, k -> new int[afterGapLen])[aSlot]++;
			}
		}
		int inversions = 0;
		for (Map.Entry<Message, Integer> otherEntry : anchorsByIdentity.entrySet()) {
			Message other = otherEntry.getKey();
			if (other == candidate || excludedAnchors.contains(other)) {
				continue;
			}
			int[] bGap = beforeGaps.get(other);
			int[] aGap = afterGaps.get(other);
			if (bGap == null || aGap == null) {
				continue;
			}
			if (!hasCommonPairSubsequence(bGap, aGap, requiredCandidate, otherEntry.getValue())) {
				inversions++;
			}
		}
		return inversions;
	}

	private static boolean hasCommonPairSubsequence(int[] bGap, int[] aGap, int requiredCandidate, int requiredOther) {
		int bCand = bGap.length - 1;
		int aCand = aGap.length - 1;
		if (bCand == requiredCandidate && aCand == requiredCandidate) {
			int matchedOther = 0;
			for (int i = 0; i <= requiredCandidate; i++) {
				matchedOther += Math.min(bGap[i], aGap[i]);
				if (matchedOther >= requiredOther) {
					return true;
				}
			}
			return false;
		}
		int[] bPref = new int[bCand + 1];
		int bTotal = 0;
		for (int i = 0; i <= bCand; i++) {
			bTotal += bGap[i];
			bPref[i] = bTotal;
		}
		int[] aPref = new int[aCand + 1];
		int aTotal = 0;
		for (int i = 0; i <= aCand; i++) {
			aTotal += aGap[i];
			aPref[i] = aTotal;
		}
		int bSlack = bCand - requiredCandidate;
		int aSlack = aCand - requiredCandidate;
		int[][] dp = new int[bSlack + 1][aSlack + 1];
		for (int du = 0; du <= bSlack; du++) {
			for (int dv = 0; dv <= aSlack; dv++) {
				dp[du][dv] = Math.min(bPref[du], aPref[dv]);
			}
		}
		int[][] next = new int[bSlack + 1][aSlack + 1];
		for (int k = 1; k < requiredCandidate; k++) {
			for (int du = 0; du <= bSlack; du++) {
				int u = k + du;
				for (int dv = 0; dv <= aSlack; dv++) {
					int v = k + dv;
					int best = 0;
					for (int pdu = 0; pdu <= du; pdu++) {
						int bDelta = bPref[u] - bPref[(k - 1) + pdu];
						for (int pdv = 0; pdv <= dv; pdv++) {
							int score = dp[pdu][pdv] + Math.min(bDelta, aPref[v] - aPref[(k - 1) + pdv]);
							if (score > best) {
								best = score;
							}
						}
					}
					next[du][dv] = best;
				}
			}
			int[][] swap = dp;
			dp = next;
			next = swap;
		}
		int lastK = requiredCandidate - 1;
		for (int du = 0; du <= bSlack; du++) {
			int bSuffix = bTotal - bPref[lastK + du];
			for (int dv = 0; dv <= aSlack; dv++) {
				if (dp[du][dv] + Math.min(bSuffix, aTotal - aPref[lastK + dv]) >= requiredOther) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean containsRemovalDirective(Object value) {
		if (value instanceof AppenderChannel.RemoveIdentifier<?> || value instanceof RemoveMessage) {
			return true;
		}
		if (value instanceof Object[] items) {
			return Arrays.stream(items).anyMatch(OverAllState::containsRemovalDirective);
		}
		if (value instanceof Collection<?> items) {
			return items.stream().anyMatch(OverAllState::containsRemovalDirective);
		}
		return false;
	}

	private static boolean hasCustomRemoveIdentifier(Object value) {
		if (value instanceof AppenderChannel.RemoveIdentifier<?>
				&& !(value instanceof RemoveByValue<?>) && !(value instanceof RemoveByHash<?>)) {
			return true;
		}
		if (value instanceof Object[] items) {
			return Arrays.stream(items).anyMatch(OverAllState::hasCustomRemoveIdentifier);
		}
		if (value instanceof Collection<?> items) {
			return items.stream().anyMatch(OverAllState::hasCustomRemoveIdentifier);
		}
		return false;
	}

	private static Map<Message, Integer> resolveCustomRemovedFromBefore(Object step, List<Message> before,
			List<Message> after, List<Message> stepMessages, Map<Message, Integer> beforeCounts,
			Map<Message, Integer> afterCounts, boolean includeRemoveIdentifiers, boolean includeRemoveMessages) {
		Map<Message, Integer> removed = new HashMap<>(
				collectPureRemovedFromBeforeCounts(step, before, includeRemoveIdentifiers, includeRemoveMessages));
		if (includeRemoveIdentifiers && hasCustomRemoveIdentifier(step)) {
			inferCustomRemovedFromBefore(before, after, stepMessages, beforeCounts, afterCounts, removed);
		}
		return removed;
	}

	private static void inferCustomRemovedFromBefore(List<Message> before, List<Message> after,
			List<Message> stepMessages, Map<Message, Integer> beforeCounts, Map<Message, Integer> afterCounts,
			Map<Message, Integer> removedFromBefore) {
		if (before.isEmpty()) {
			return;
		}
		Map<Message, Integer> stepCounts = countMessages(stepMessages);
		Map<Message, Integer> beforeIdCounts = countByIdentity(before);
		Map<Message, Integer> afterIdCounts = countByIdentity(after);
		Map<Message, Integer> stepIdCounts = countByIdentity(stepMessages);

		// 1. Identity drops: references in before not supplied by step whose reference count decreased
		Map<Message, Integer> identityRemovedByValue = new HashMap<>();
		for (Map.Entry<Message, Integer> entry : beforeIdCounts.entrySet()) {
			Message ref = entry.getKey();
			if (stepIdCounts.containsKey(ref)) {
				continue;
			}
			int drop = entry.getValue() - afterIdCounts.getOrDefault(ref, 0);
			if (drop > 0) {
				identityRemovedByValue.merge(ref, drop, Integer::sum);
			}
		}
		for (Map.Entry<Message, Integer> entry : identityRemovedByValue.entrySet()) {
			Message value = entry.getKey();
			if (!stepCounts.containsKey(value)) {
				continue;
			}
			int capped = Math.min(beforeCounts.getOrDefault(value, 0),
					Math.max(removedFromBefore.getOrDefault(value, 0), entry.getValue()));
			removedFromBefore.put(value, capped);
		}

		// 2. Prefix-subsequence shift: displaced prefix entries appearing in both stepMessages and committed tail
		if (!after.equals(before)) {
			Map<Message, Integer> replacedSoFar = computeReplacedRemovals(beforeCounts, afterCounts, removedFromBefore);
			List<Message> expectedUntouchedBefore = stripRemovedFromBefore(before, beforeCounts, afterCounts,
					replacedSoFar);
			int bi = 0;
			int prefixLen = 0;
			Map<Message, Integer> matchedPrefixCounts = new HashMap<>();
			while (prefixLen < after.size()) {
				Message target = after.get(prefixLen);
				while (bi < expectedUntouchedBefore.size() && !expectedUntouchedBefore.get(bi).equals(target)) {
					bi++;
				}
				if (bi >= expectedUntouchedBefore.size()) {
					break;
				}
				matchedPrefixCounts.merge(target, 1, Integer::sum);
				bi++;
				prefixLen++;
			}
			Map<Message, Integer> remainingBeforeCounts = countMessages(expectedUntouchedBefore);
			Map<Message, Integer> tailCounts = new HashMap<>();
			for (int j = prefixLen; j < after.size(); j++) {
				tailCounts.merge(after.get(j), 1, Integer::sum);
			}
			for (Map.Entry<Message, Integer> entry : remainingBeforeCounts.entrySet()) {
				Message msg = entry.getKey();
				int displaced = entry.getValue() - matchedPrefixCounts.getOrDefault(msg, 0);
				int inTail = tailCounts.getOrDefault(msg, 0);
				int inStep = stepCounts.getOrDefault(msg, 0);
				int add = Math.min(displaced, Math.min(inTail, inStep));
				if (add > 0) {
					int capped = Math.min(beforeCounts.getOrDefault(msg, 0),
							removedFromBefore.getOrDefault(msg, 0) + add);
					removedFromBefore.put(msg, capped);
				}
			}
		}
	}

	private static Map<Message, Integer> countByIdentity(List<Message> messages) {
		Map<Message, Integer> counts = new IdentityHashMap<>();
		for (Message msg : messages) {
			counts.merge(msg, 1, Integer::sum);
		}
		return counts;
	}

	private static Map<Message, Integer> collectPureRemovedFromBeforeCounts(Object step, List<Message> before,
			boolean includeRemoveIdentifiers, boolean includeRemoveMessages) {
		if (before.isEmpty() || (!includeRemoveIdentifiers && !includeRemoveMessages)) {
			return Map.of();
		}
		Map<Message, Integer> availableByValue = countMessages(before);
		Map<Integer, Deque<Message>> availableByHash = new HashMap<>();
		Map<Object, Deque<Message>> availableById = new HashMap<>();
		for (Message msg : before) {
			availableByHash.computeIfAbsent(Objects.hashCode(msg), k -> new ArrayDeque<>()).addLast(msg);
			Object id = msg.getMetadata().get("messageId");
			if (id != null) {
				availableById.computeIfAbsent(id, k -> new ArrayDeque<>()).addLast(msg);
			}
		}
		Map<Message, Integer> removed = new HashMap<>();
		collectPureRemovedRecursive(step, availableByValue, availableByHash, availableById, removed,
				includeRemoveIdentifiers, includeRemoveMessages);
		return removed;
	}

	private static void collectPureRemovedRecursive(Object node, Map<Message, Integer> availableByValue,
			Map<Integer, Deque<Message>> availableByHash, Map<Object, Deque<Message>> availableById,
			Map<Message, Integer> removed, boolean includeRemoveIdentifiers, boolean includeRemoveMessages) {
		if (node instanceof RemoveByValue<?> byValue) {
			if (includeRemoveIdentifiers && byValue.value() instanceof Message msg) {
				int rem = availableByValue.getOrDefault(msg, 0);
				if (rem > 0) {
					availableByValue.put(msg, rem - 1);
					removed.merge(msg, 1, Integer::sum);
				}
			}
			return;
		}
		if (node instanceof RemoveByHash<?> byHash) {
			if (!includeRemoveIdentifiers) {
				return;
			}
			Deque<Message> bucket = availableByHash.get(Objects.hashCode(byHash.value()));
			while (bucket != null && !bucket.isEmpty()) {
				Message candidate = bucket.pollFirst();
				int rem = availableByValue.getOrDefault(candidate, 0);
				if (rem > 0) {
					availableByValue.put(candidate, rem - 1);
					removed.merge(candidate, 1, Integer::sum);
					return;
				}
			}
			return;
		}
		if (node instanceof RemoveMessage byId) {
			if (!includeRemoveMessages) {
				return;
			}
			Deque<Message> bucket = availableById.get(byId.id());
			while (bucket != null && !bucket.isEmpty()) {
				Message candidate = bucket.pollFirst();
				int rem = availableByValue.getOrDefault(candidate, 0);
				if (rem > 0) {
					availableByValue.put(candidate, rem - 1);
					removed.merge(candidate, 1, Integer::sum);
				}
			}
			return;
		}
		if (node instanceof Object[] items) {
			for (Object item : items) {
				collectPureRemovedRecursive(item, availableByValue, availableByHash, availableById, removed,
						includeRemoveIdentifiers, includeRemoveMessages);
			}
		}
		else if (node instanceof Collection<?> items) {
			for (Object item : items) {
				collectPureRemovedRecursive(item, availableByValue, availableByHash, availableById, removed,
						includeRemoveIdentifiers, includeRemoveMessages);
			}
		}
	}

	private static List<Message> extractMessages(Object source) {
		if (source == null || source == MARK_FOR_REMOVAL) {
			return List.of();
		}
		List<Message> result = new ArrayList<>();
		collectMessages(source, result);
		return result;
	}

	private static void collectMessages(Object source, Collection<Message> target) {
		if (source instanceof Optional<?> opt) {
			collectMessages(opt.orElse(null), target);
		}
		else if (source instanceof Message msg) {
			target.add(msg);
		}
		else if (source instanceof SequentialUpdates nested) {
			for (Object item : nested.updates()) {
				collectMessages(item, target);
			}
		}
		else if (source instanceof Object[] items) {
			for (Object item : items) {
				collectMessages(item, target);
			}
		}
		else if (source instanceof Collection<?> items) {
			for (Object item : items) {
				collectMessages(item, target);
			}
		}
	}

	private static Map<Message, Integer> countMessages(List<Message> messages) {
		Map<Message, Integer> counts = new HashMap<>();
		for (Message msg : messages) {
			counts.merge(msg, 1, Integer::sum);
		}
		return counts;
	}

	private static <T, K, U> Collector<T, ?, Map<K, U>> toMapRemovingNulls(Function<? super T, ? extends K> keyMapper,
			Function<? super T, ? extends U> valueMapper, BinaryOperator<U> mergeFunction) {
		return Collector.of(HashMap::new, (map, element) -> {
			K key = keyMapper.apply(element);
			U value = valueMapper.apply(element);
			if (value == null) {
				map.remove(key);
			}
			else {
				map.merge(key, value, mergeFunction);
			}
		}, (map1, map2) -> {
			map2.forEach((key, value) -> {
				if (value != null) {
					map1.merge(key, value, mergeFunction);
				}
			});
			return map1;
		}, Collector.Characteristics.UNORDERED);
	}

	private static <T, K, U> Collector<T, ?, Map<K, U>> toMapAllowingNulls(Function<? super T, ? extends K> keyMapper,
			Function<? super T, ? extends U> valueMapper) {
		return Collector.of(HashMap::new,
				(map, element) -> map.put(keyMapper.apply(element), valueMapper.apply(element)), (map1, map2) -> {
					map1.putAll(map2);
					return map1;
				}, Collector.Characteristics.UNORDERED);
	}

	/**
	 * Merges the current value with the new value using the appropriate merge function.
	 * @param currentValue the current value
	 * @param newValue the new value
	 * @return the merged value
	 */
	private static Object mergeFunction(Object currentValue, Object newValue) {
		return newValue;
	}

	/**
	 * Key strategies map.
	 * @return the map
	 */
	public Map<String, KeyStrategy> keyStrategies() {
		return keyStrategies;
	}

	/**
	 * The rules that apply a strategy to every state key matching a predicate.
	 * @return the rules of this state
	 */
	public List<KeyStrategyRule> keyStrategyRules() {
		return keyStrategyRules;
	}

	/**
	 * Data map.
	 * @return the map
	 */
	public final Map<String, Object> data() {
		return data != null ? CheckpointStateValues.readOnly(data) : unmodifiableMap(new HashMap<>());
	}

	/**
	 * Value optional.
	 * @param <T> the type parameter
	 * @param key the key
	 * @return the optional
	 */
	public final <T> Optional<T> value(String key) {
		return ofNullable((T) data().get(key));
	}

	/**
	 * Value optional.
	 * @param <T> the type parameter
	 * @param key the key
	 * @param type the type
	 * @return the optional
	 */
	public final <T> Optional<T> value(String key, Class<T> type) {
		if (type == null) {
			return value(key);
		}

		Object value = data().get(key);
		if (value == null) {
			return Optional.empty();
		}

		try {
			// Direct type conversion
			if (type.isInstance(value)) {
				return ofNullable(type.cast(value));
			}

			// Special handling for List type
			if (List.class.isAssignableFrom(type) && value instanceof List) {
				@SuppressWarnings("unchecked")
				T castedList = (T) value;
				return ofNullable(castedList);
			}

			// If no match, try direct conversion (maintain original behavior)
			return ofNullable(type.cast(value));
		}
		catch (ClassCastException e) {
			// Return empty Optional when conversion fails
			return Optional.empty();
		}
	}

	/**
	 * Value t.
	 * @param <T> the type parameter
	 * @param key the key
	 * @param defaultValue the default value
	 * @return the t
	 */
	public final <T> T value(String key, T defaultValue) {
		return (T) value(key).orElse(defaultValue);
	}

	/**
	 * Gets the Store instance for long-term memory storage.
	 * @return The Store instance, may be null
	 */
	public Store getStore() {
		return store;
	}

	@Override
	public String toString() {
		Map<String, Object> stateView = new LinkedHashMap<>();
		stateView.put("data", this.data);
		Map<String, Object> jsonView = new LinkedHashMap<>();
		jsonView.put("OverAllState", stateView);
		try {
			return new JsonHelper().toJson(jsonView);
		}
		catch (RuntimeException ex) {
			return "OverAllState{" + "data=" + data + '\'' + '}';
		}
	}

}
