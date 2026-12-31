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

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointDeltaReducer;

import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.store.Store;
import io.micrometer.observation.ObservationRegistry;

import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.stream.Collectors;

import static java.util.Optional.ofNullable;

/**
 * class is a configuration container for defining compile settings and behaviors. It
 * includes various fields and methods to manage checkpoint savers and interrupts,
 * providing both deprecated and current accessors.
 */
public class CompileConfig {

	// ================================================================================================================
	// Configuration Fields
	// ================================================================================================================

	private SaverConfig saverConfig = new SaverConfig().register(MemorySaver.builder().build());
	private boolean releaseThread = false;
	private boolean taskCheckpoints;
	private CheckpointBlobStore checkpointBlobStore;
	private Set<String> externalCheckpointKeys = Set.of();
	private Set<String> untrackedCheckpointKeys = Set.of();
	private Set<String> appendDeltaCheckpointKeys = Set.of();
	private Set<String> deltaCheckpointKeys = Set.of();
	private Set<CheckpointDeltaReducer> checkpointDeltaReaders = Set.of();
	private Map<String, NodeExecutionPolicy> nodePolicies = Map.of();
	private Store store;

	private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;
	private final Deque<GraphLifecycleListener> lifecycleListeners = new LinkedBlockingDeque<>(25);

	// private BaseCheckpointSaver checkpointSaver; // replaced with SaverConfig
	private Set<String> interruptsBefore = Set.of();
	private Set<String> interruptsAfter = Set.of();
	private boolean interruptBeforeEdge = false;

	private int recursionLimit = 100;

	// ================================================================================================================
	// Getter Methods
	// ================================================================================================================

	public int recursionLimit() {
		return recursionLimit;
	}

	/**
	 * Returns the current state of the thread release flag.
	 *
	 * @see BaseCheckpointSaver#release(RunnableConfig)
	 * @return true if the thread has been released, false otherwise
	 */
	public boolean releaseThread() {
		return releaseThread;
	}

	public boolean taskCheckpoints() {
		return taskCheckpoints;
	}

	public Optional<CheckpointBlobStore> checkpointBlobStore() {
		return Optional.ofNullable(checkpointBlobStore);
	}

	public Set<String> externalCheckpointKeys() {
		return externalCheckpointKeys;
	}

	public Set<String> untrackedCheckpointKeys() {
		return untrackedCheckpointKeys;
	}

	public Set<String> appendDeltaCheckpointKeys() {
		return appendDeltaCheckpointKeys;
	}

	public Set<String> deltaCheckpointKeys() {
		return deltaCheckpointKeys;
	}

	public Set<CheckpointDeltaReducer> checkpointDeltaReaders() {
		return checkpointDeltaReaders;
	}

	public Optional<NodeExecutionPolicy> nodePolicy(String nodeId) {
		return ofNullable(nodePolicies.get(nodeId));
	}

	/**
	 * Gets an unmodifiable list of node lifecycle listeners.
	 * @return The list of lifecycle listeners.
	 */
	public Queue<GraphLifecycleListener> lifecycleListeners() {
		return lifecycleListeners;
	}

	/**
	 * Gets observation registry for monitoring and tracing.
	 * @return The observation registry instance.
	 */
	public ObservationRegistry observationRegistry() {
		return observationRegistry;
	}

	/**
	 * return the current state of option concerning whether to interrupt the graph
	 * execution before evaluating conditional edges
	 * @return true if option is enabled, false otherwise
	 */
	public boolean interruptBeforeEdge() {
		return interruptBeforeEdge;
	}

	/**
	 * Returns the set of interrupts that will occur before the specified node.
	 * @return An unmodifiable set of interruptible nodes.
	 */
	public Set<String> interruptsBefore() {
		return interruptsBefore;
	}

	/**
	 * Returns the set of interrupts that will occur after the specified node.
	 * @return An unmodifiable set of interruptible nodes.
	 */
	public Set<String> interruptsAfter() {
		return interruptsAfter;
	}

	/**
	 * Retrieves the default checkpoint saver from the saver configuration.
	 * @return An Optional containing the default checkpoint saver if available;
	 * otherwise, empty.
	 */
	public Optional<BaseCheckpointSaver> checkpointSaver() {
		return ofNullable(saverConfig.get());
	}

	/**
	 * Gets the Store instance for long-term memory storage.
	 * @return The Store instance, may be null
	 */
	public Store getStore() {
		return store;
	}

	/**
	 * Sets the Store instance for long-term memory storage.
	 * @param store The Store instance to set
	 */
	public void setStore(Store store) {
		this.store = store;
	}

	// ================================================================================================================
	// Builder Methods
	// ================================================================================================================

	/**
	 * Returns a new instance of the builder with default configuration settings.
	 * @return A new Builder instance.
	 */
	public static Builder builder() {
		return new Builder(new CompileConfig());
	}

	/**
	 * Returns a new instance of the builder initialized with the provided configuration.
	 * @param config The compile configuration to use as a base.
	 * @return A new Builder instance initialized with the given configuration.
	 */
	public static Builder builder(CompileConfig config) {
		return new Builder(config);
	}

	/**
	 * Builder class for creating instances of CompileConfig. It allows setting various
	 * options such as savers, interrupts, and lifecycle listeners in a fluent manner.
	 */
	public static class Builder {

		private final CompileConfig config;

		/**
		 * Initializes the builder with the provided compile configuration.
		 * @param config The base configuration to start from.
		 */
		protected Builder(CompileConfig config) {
			this.config = new CompileConfig(config);
		}

		public Builder recursionLimit(int recursionLimit) {
			if( recursionLimit <= 0 ) {
				throw new IllegalArgumentException("recursionLimit must be > 0!");
			}
			this.config.recursionLimit = recursionLimit;
			return this;
		}

		/**
		 * Saves completed parallel task writes before the step is committed so a
		 * resumed run can reuse them. Enable after the checkpoint readers have been upgraded.
		 * JDBC savers running with schema creation disabled require the
		 * {@code graph_execution_lease} table defined by the saver.
		 * @param enabled whether to persist task progress
		 * @return this builder
		 */
		public Builder taskCheckpoints(boolean enabled) {
			this.config.taskCheckpoints = enabled;
			return this;
		}

		/** Configures the blob store used to write and resolve external checkpoint values. */
		public Builder checkpointBlobStore(CheckpointBlobStore store) {
			this.config.checkpointBlobStore = Objects.requireNonNull(store, "checkpoint blob store");
			return this;
		}

		/** Selects top-level state keys whose checkpoint values are stored externally. */
		public Builder externalizeCheckpointKeys(String... keys) {
			this.config.externalCheckpointKeys = Set.of(keys);
			return this;
		}

		/**
		 * Keeps the selected top-level state keys in memory for the current run and
		 * omits them from checkpoints. Supply them again or recompute them on resume.
		 */
		public Builder untrackedCheckpointKeys(String... keys) {
			this.config.untrackedCheckpointKeys = Set.of(keys);
			return this;
		}

		/**
		 * Opts transactionally managed external keys with AppendStrategy into bounded append deltas
		 * for string lists. Other value shapes continue to use single-body snapshots.
		 */
		public Builder checkpointAppendDeltaKeys(String... keys) {
			this.config.appendDeltaCheckpointKeys = Set.of(keys);
			return this;
		}

		/**
		 * Enables replayable updates for the selected transactionally managed external keys. Each
		 * key must use AppendStrategy, MessageIdStrategy or a CheckpointDeltaReducer.
		 */
		public Builder checkpointDeltaKeys(String... keys) {
			this.config.deltaCheckpointKeys = Set.of(keys);
			return this;
		}

		/** Registers an older custom reducer for historical replay without enabling writes. */
		public Builder registerCheckpointDeltaReader(CheckpointDeltaReducer reducer) {
			var readers = new LinkedHashSet<>(config.checkpointDeltaReaders);
			readers.add(Objects.requireNonNull(reducer, "checkpoint delta reducer"));
			this.config.checkpointDeltaReaders = Set.copyOf(readers);
			return this;
		}

		/**
		 * Configures execution options for the node with this ID.
		 * @param nodeId the node ID
		 * @param policy execution options
		 * @return this builder
		 */
		public Builder nodePolicy(String nodeId, NodeExecutionPolicy policy) {
			var policies = new HashMap<>(config.nodePolicies);
			policies.put(Objects.requireNonNull(nodeId, "Node ID must not be null"),
					Objects.requireNonNull(policy, "Node policy must not be null"));
			config.nodePolicies = Map.copyOf(policies);
			return this;
		}

		/**
		 * Sets whether the thread should be released during execution.
		 * @param releaseThread Flag indicating whether to release the thread.
		 * @see BaseCheckpointSaver#release(RunnableConfig)
		 * @return This builder instance for method chaining.
		 */
		public Builder releaseThread(boolean releaseThread) {
			this.config.releaseThread = releaseThread;
			return this;
		}

		/**
		 * Sets the observation registry for monitoring and tracing.
		 * @param observationRegistry The ObservationRegistry to use.
		 * @return This builder instance for method chaining.
		 */
		public Builder observationRegistry(ObservationRegistry observationRegistry) {
			this.config.observationRegistry = observationRegistry;
			return this;
		}

		/**
		 * Sets the saver configuration for checkpoints.
		 * @param saverConfig The SaverConfig to use.
		 * @return This builder instance for method chaining.
		 */
		public Builder saverConfig(SaverConfig saverConfig) {
			this.config.saverConfig = saverConfig;
			return this;
		}

		/**
		 * Sets individual interrupt points that trigger before node execution using
		 * varargs.
		 * @param interruptBefore One or more strings representing interrupt points.
		 * @return This builder instance for method chaining.
		 */
		public Builder interruptBefore(String... interruptBefore) {
			this.config.interruptsBefore = Set.of(interruptBefore);
			return this;
		}

		/**
		 * Sets individual interrupt points that trigger after node execution using
		 * varargs.
		 * @param interruptAfter One or more strings representing interrupt points.
		 * @return This builder instance for method chaining.
		 */
		public Builder interruptAfter(String... interruptAfter) {
			this.config.interruptsAfter = Set.of(interruptAfter);
			return this;
		}

		/**
		 * Sets multiple interrupt points that trigger before node execution from a
		 * collection.
		 * @param interruptsBefore Collection of strings representing interrupt points.
		 * @return This builder instance for method chaining.
		 */
		public Builder interruptsBefore(Collection<String> interruptsBefore) {
			this.config.interruptsBefore = interruptsBefore.stream().collect(Collectors.toUnmodifiableSet());
			return this;
		}

		/**
		 * Sets whether to interrupt the graph execution before evaluating conditional
		 * edges.
		 * <p>
		 * By default, interruptions happen after a node has finished executing. If this
		 * is set to {@code true}, the interruption will occur after the node finishes but
		 * *before* any of its conditional edges are evaluated. This allows for inspecting
		 * the state before a branch is chosen.
		 * @param interruptBeforeEdge if {@code true}, interrupt before evaluating edges,
		 * otherwise interrupt after.
		 * @return The current {@code Builder} instance for method chaining.
		 */
		public Builder interruptBeforeEdge(boolean interruptBeforeEdge) {
			this.config.interruptBeforeEdge = interruptBeforeEdge;
			return this;
		}

		/**
		 * Sets multiple interrupt points that trigger after node execution from a
		 * collection.
		 * @param interruptsAfter Collection of strings representing interrupt points.
		 * @return This builder instance for method chaining.
		 */
		public Builder interruptsAfter(Collection<String> interruptsAfter) {
			this.config.interruptsAfter = interruptsAfter.stream().collect(Collectors.toUnmodifiableSet());
			return this;
		}

		/**
		 * Adds a lifecycle listener to monitor node execution events.
		 * @param listener The NodeLifecycleListener to add.
		 * @return This builder instance for method chaining.
		 */
		public Builder withLifecycleListener(GraphLifecycleListener listener) {
			this.config.lifecycleListeners.offer(listener);
			return this;
		}

		/**
		 * Sets the Store instance for long-term memory storage.
		 * @param store The Store instance to use.
		 * @return This builder instance for method chaining.
		 */
		public Builder store(Store store) {
			this.config.store = store;
			return this;
		}

		/**
		 * Finalizes the configuration and returns the compiled instance.
		 * @return The configured CompileConfig object.
		 */
		public CompileConfig build() {
			if (config.untrackedCheckpointKeys.stream().anyMatch(config.externalCheckpointKeys::contains)) {
				throw new IllegalStateException("Untracked checkpoint keys cannot also be externalized");
			}
			if (!config.externalCheckpointKeys.isEmpty() && config.checkpointBlobStore == null) {
				throw new IllegalStateException("External checkpoint keys require a checkpoint blob store");
			}
			if (!config.externalCheckpointKeys.containsAll(config.appendDeltaCheckpointKeys)) {
				throw new IllegalStateException("Append delta checkpoint keys must be external checkpoint keys");
			}
			if (!config.externalCheckpointKeys.containsAll(config.deltaCheckpointKeys)) {
				throw new IllegalStateException("Delta checkpoint keys must be external checkpoint keys");
			}
			if (config.deltaCheckpointKeys.stream().anyMatch(config.appendDeltaCheckpointKeys::contains)) {
				throw new IllegalStateException("Choose one checkpoint delta strategy per key");
			}
			return config;
		}

	}

	// ================================================================================================================
	// Constructors
	// ================================================================================================================

	/**
	 * Default constructor used internally to create a new configuration with default
	 * settings. Made private to ensure all instances are created through the builder
	 * pattern.
	 */
	private CompileConfig() {
	}

	/**
	 * Copy constructor to create a new instance based on an existing configuration.
	 * @param config The configuration to copy.
	 */
	private CompileConfig(CompileConfig config) {
		this.saverConfig = config.saverConfig;
		this.interruptsBefore = config.interruptsBefore;
		this.interruptsAfter = config.interruptsAfter;
		this.releaseThread = config.releaseThread;
		this.taskCheckpoints = config.taskCheckpoints;
		this.checkpointBlobStore = config.checkpointBlobStore;
		this.externalCheckpointKeys = config.externalCheckpointKeys;
		this.untrackedCheckpointKeys = config.untrackedCheckpointKeys;
		this.appendDeltaCheckpointKeys = config.appendDeltaCheckpointKeys;
		this.deltaCheckpointKeys = config.deltaCheckpointKeys;
		this.checkpointDeltaReaders = config.checkpointDeltaReaders;
		this.nodePolicies = config.nodePolicies;
		this.recursionLimit = config.recursionLimit;
		this.lifecycleListeners.addAll(config.lifecycleListeners);
		this.observationRegistry = config.observationRegistry;
		this.interruptBeforeEdge = config.interruptBeforeEdge;
		this.store = config.store;
	}

}
