/*
 * Copyright 2025-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.checkpoint;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointDelta.Pending;

import java.io.Serializable;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Internal state map that materializes external values only when read. Framework
 * copies of this map can preserve references without exposing them as state values.
 */
public final class CheckpointStateValues extends AbstractMap<String, Object> implements Serializable {

	private static final long serialVersionUID = 1L;

	private final Map<String, Object> entries;

	private final boolean readOnly;

	private final transient CheckpointBlobs deltaOwner;

	private final transient Set<String> untrackedKeys;

	CheckpointStateValues(Map<String, Object> entries) {
		this(entries, false, null, Set.of());
	}

	private CheckpointStateValues(Map<String, Object> entries, boolean readOnly, CheckpointBlobs deltaOwner,
			Set<String> untrackedKeys) {
		this.entries = entries;
		this.readOnly = readOnly;
		this.deltaOwner = deltaOwner;
		this.untrackedKeys = untrackedKeys;
	}

	static Map<String, Object> live(Map<String, Object> values, CheckpointBlobs deltaOwner) {
		Set<String> untracked = values instanceof CheckpointStateValues state ? state.untrackedKeys : Set.of();
		return new CheckpointStateValues(new LinkedHashMap<>(raw(values)), false, deltaOwner, untracked);
	}

	/** Keeps runtime-only values by reference when creating execution snapshots. */
	public static Map<String, Object> withUntrackedKeys(Map<String, Object> values, Set<String> keys) {
		if (keys.isEmpty() && !(values instanceof CheckpointStateValues)) {
			return values;
		}
		if (values instanceof CheckpointStateValues state && keys.equals(state.untrackedKeys)) {
			return values;
		}
		var owner = values instanceof CheckpointStateValues state ? state.deltaOwner : null;
		return new CheckpointStateValues(new LinkedHashMap<>(raw(values)), false, owner, keys);
	}

	/** Projects state without materializing any external value. */
	public static Map<String, Object> omitKeys(Map<String, Object> values, Set<String> keys) {
		if (keys.stream().noneMatch(values::containsKey)) {
			return values;
		}
		var result = copy(values);
		keys.forEach(key -> removeWithoutReading(result, key));
		return result;
	}

	static Map<String, Object> emptyLike(Map<String, Object> values, boolean keepDeferredValues) {
		var entries = new HashMap<String, Object>();
		return values instanceof CheckpointStateValues state && (keepDeferredValues || !state.untrackedKeys.isEmpty())
				? new CheckpointStateValues(entries, false, null, state.untrackedKeys) : entries;
	}

	static Map<String, Object> raw(Map<String, Object> values) {
		return values instanceof CheckpointStateValues state ? state.entries : values;
	}

	public static Map<String, Object> readOnly(Map<String, Object> values) {
		return values instanceof CheckpointStateValues state
				? new CheckpointStateValues(state.entries, true, state.deltaOwner, state.untrackedKeys)
				: Collections.unmodifiableMap(values);
	}

	public static Map<String, Object> copy(Map<String, Object> values) {
		return values instanceof CheckpointStateValues state
				? live(values, state.deltaOwner) : new LinkedHashMap<>(values);
	}

	/** Copies an execution or output snapshot without fetching unopened bodies. */
	public static Map<String, Object> copy(Map<String, Object> values, Function<Object, Object> copyValue) {
		var copy = new LinkedHashMap<String, Object>();
		if (values instanceof CheckpointStateValues state) {
			state.entries.forEach((key, value) -> {
				var copied = state.untrackedKeys.contains(key) ? value
						: value instanceof Deferred deferred ? deferred.copy(copyValue) : copyValue.apply(value);
				copy.put(key, copied);
			});
			return new CheckpointStateValues(copy, false, state.deltaOwner, state.untrackedKeys);
		}
		values.forEach((key, value) -> copy.put(key, copyValue.apply(value)));
		return copy;
	}

	/** Reads the previous value for a reducer without exposing it to application code. */
	public static Object reducerValue(Map<String, Object> values, String key) {
		Object value = raw(values).get(key);
		return value instanceof Deferred deferred ? deferred.get() : value;
	}

	public static boolean tracksDeltas(Map<String, Object> values) {
		return values instanceof CheckpointStateValues state && state.deltaOwner != null;
	}

	/**
	 * Applies and captures a replayable input when a persisted base is available.
	 * The caller applies the regular reducer path for unavailable or unsafe bases.
	 */
	public static boolean applyDelta(Map<String, Object> values, String key, KeyStrategy strategy, Object update) {
		if (!(values instanceof CheckpointStateValues state) || state.deltaOwner == null
				|| !(state.entries.get(key) instanceof Deferred previous)) {
			return false;
		}
		var pending = state.deltaOwner.captureDelta(key, strategy, update, previous);
		if (pending == null) {
			return false;
		}
		var value = strategy.apply(previous.get(), update);
		if (value == OverAllState.MARK_FOR_REMOVAL) {
			state.entries.put(key, value);
			return true;
		}
		state.entries.put(key, value == null ? null : previous.withDelta(value, pending));
		return true;
	}

	public static void putWithoutReading(Map<String, Object> values, String key, Object value) {
		var entries = raw(values);
		if (value != null && !(value instanceof Deferred) && entries.get(key) instanceof Deferred deferred) {
			if (deferred.deltaExposed != null) {
				value = deferred.withFallback(value);
			}
			else if (value instanceof List<?> && deferred.trackAppends) {
				value = deferred.withValue(value);
			}
		}
		entries.put(key, value);
	}

	public static void removeWithoutReading(Map<String, Object> values, String key) {
		raw(values).remove(key);
	}

	public static boolean isDeferred(Map<String, Object> values, String key) {
		return raw(values).get(key) instanceof Deferred;
	}

	public static void copyEntries(Map<String, Object> target, Map<String, Object> source) {
		raw(target).putAll(raw(source));
	}

	/** Returns the target after applying an overlay, retaining unresolved values. */
	public static Map<String, Object> overlay(Map<String, Object> target, Map<String, Object> source) {
		if (source instanceof CheckpointStateValues state && !(target instanceof CheckpointStateValues)) {
			target = new CheckpointStateValues(new LinkedHashMap<>(target), false, state.deltaOwner, state.untrackedKeys);
		}
		copyEntries(target, source);
		return target;
	}

	public static boolean copyDeferredValue(Map<String, Object> target, Map<String, Object> source, String key) {
		if (target instanceof CheckpointStateValues && raw(source).get(key) instanceof Deferred deferred) {
			Deferred copy = deferred.copyReference();
			if (copy != null) {
				putWithoutReading(target, key, copy);
				return true;
			}
		}
		return false;
	}

	private Object writeReplace() {
		var values = new LinkedHashMap<>(this);
		return readOnly ? Collections.unmodifiableMap(values) : values;
	}

	@Override
	public Object get(Object key) {
		return resolve(entries.get(key));
	}

	private static Object resolve(Object value) {
		return value instanceof Deferred deferred ? deferred.expose() : value;
	}

	@Override
	public boolean containsKey(Object key) {
		return entries.containsKey(key);
	}

	@Override
	public Set<String> keySet() {
		return readOnly ? Collections.unmodifiableSet(entries.keySet()) : entries.keySet();
	}

	@Override
	public int size() {
		return entries.size();
	}

	@Override
	public Object put(String key, Object value) {
		requireWritable();
		return resolve(entries.put(key, value));
	}

	@Override
	public Object remove(Object key) {
		requireWritable();
		return resolve(entries.remove(key));
	}

	@Override
	public void clear() {
		requireWritable();
		entries.clear();
	}

	private void requireWritable() {
		if (readOnly) {
			throw new UnsupportedOperationException();
		}
	}

	@Override
	public Set<Entry<String, Object>> entrySet() {
		return new AbstractSet<>() {
			@Override
			public Iterator<Entry<String, Object>> iterator() {
				var iterator = entries.entrySet().iterator();
				return new Iterator<>() {
					@Override
					public boolean hasNext() {
						return iterator.hasNext();
					}

					@Override
					public Entry<String, Object> next() {
						var entry = iterator.next();
						return new Entry<>() {
							@Override
							public String getKey() {
								return entry.getKey();
							}

							@Override
							public Object getValue() {
								return resolve(entry.getValue());
							}

							@Override
							public Object setValue(Object value) {
								requireWritable();
								return resolve(entry.setValue(value));
							}

							@Override
							public boolean equals(Object other) {
								return other instanceof Entry<?, ?> candidate
										&& Objects.equals(getKey(), candidate.getKey())
										&& Objects.equals(getValue(), candidate.getValue());
							}

							@Override
							public int hashCode() {
								return Objects.hashCode(getKey()) ^ Objects.hashCode(getValue());
							}

							@Override
							public String toString() {
								return getKey() + "=" + getValue();
							}
						};
					}

					@Override
					public void remove() {
						requireWritable();
						iterator.remove();
					}
				};
			}

			@Override
			public int size() {
				return entries.size();
			}
		};
	}

	static final class Deferred {

		private static final Object UNREAD = new Object();

		private final CheckpointBlobStore store;

		private final Map<String, String> reference;

		private final Supplier<Object> loader;

		private final boolean trackAppends;

		private final AtomicBoolean deltaExposed;

		private final Pending pending;

		private final boolean snapshotRequired;

		private Object value = UNREAD;

		private List<?> appendBaseline;

		private Object observed;

		Deferred(CheckpointBlobStore store, Map<String, String> reference, Supplier<Object> loader,
				boolean trackAppends, boolean trackDeltas) {
			this(store, reference, loader, UNREAD, trackAppends, null,
					trackDeltas ? new AtomicBoolean() : null, Pending.EMPTY, false);
		}

		Deferred(CheckpointBlobStore store, Map<String, String> reference, Supplier<Object> loader, Object value,
				boolean trackAppends, List<?> appendBaseline, AtomicBoolean deltaExposed, Pending pending,
				boolean snapshotRequired) {
			this.store = store;
			this.reference = Map.copyOf(reference);
			this.loader = loader;
			this.value = value;
			this.trackAppends = trackAppends;
			this.appendBaseline = appendBaseline;
			this.deltaExposed = deltaExposed;
			this.pending = pending;
			this.snapshotRequired = snapshotRequired;
		}

		CheckpointBlobStore store() {
			return store;
		}

		Map<String, String> reference() {
			return reference;
		}

		synchronized Object get() {
			if (value == UNREAD) {
				value = loader.get();
				if (trackAppends && value instanceof List<?> list && list.stream().allMatch(String.class::isInstance)) {
					appendBaseline = List.copyOf(list);
				}
			}
			return value;
		}

		synchronized Map<String, String> reusableReference() {
			// A mutable value may have been edited by the node that obtained it.
			return !snapshotRequired && pending.bytes() == 0
					&& (value == UNREAD || value instanceof String || canTrackDelta()) ? reference : null;
		}

		synchronized Object copy(Function<Object, Object> copyValue) {
			if (deltaExposed != null && value != UNREAD) {
				// Some user-defined values can be shared by the copy utility. Preserve
				// a view of the original value before handing out a potentially shallow copy.
				observeValue();
				return withValue(copyValue.apply(value));
			}
			var deferred = copyReference();
			if (deferred != null) {
				return deferred;
			}
			var copy = copyValue.apply(value);
			return trackAppends ? withValue(copy) : copy;
		}

		synchronized Deferred copyReference() {
			if (snapshotRequired || pending.bytes() != 0 || (value != UNREAD && !(value instanceof String))) {
				return null;
			}
			return new Deferred(store, reference, loader, value, trackAppends, appendBaseline,
					deltaExposed == null ? null : new AtomicBoolean(), Pending.EMPTY, false);
		}

		synchronized List<?> appendBaseline() {
			return appendBaseline;
		}

		private synchronized Deferred withValue(Object value) {
			return withDelta(value, pending);
		}

		private synchronized Deferred withDelta(Object value, Pending next) {
			var updated = new Deferred(store, reference, loader, value, trackAppends, appendBaseline, deltaExposed, next,
					snapshotRequired);
			updated.observeValue();
			return updated;
		}

		private synchronized Deferred withFallback(Object value) {
			var updated = new Deferred(store, reference, loader, value, false, null, deltaExposed, Pending.EMPTY, true);
			if (observed != null) {
				updated.observeValue();
			}
			return updated;
		}

		synchronized Object expose() {
			Object current = get();
			observeValue();
			return current;
		}

		private void observeValue() {
			if (deltaExposed != null && !deltaExposed.get() && observed == null && !CheckpointDelta.immutable(value)) {
				observed = CheckpointDelta.observe(value);
				if (observed == null) {
					deltaExposed.set(true);
				}
			}
		}

		synchronized boolean canTrackDelta() {
			if (deltaExposed == null || deltaExposed.get() || snapshotRequired) {
				return false;
			}
			if (observed != null && !observed.equals(CheckpointDelta.observe(value))) {
				deltaExposed.set(true);
				return false;
			}
			return true;
		}

		Deferred observeLiveValue() {
			observeValue();
			return this;
		}

		AtomicBoolean deltaExposure() {
			return deltaExposed == null ? new AtomicBoolean() : deltaExposed;
		}

		Pending pending() {
			return pending;
		}

	}

}
