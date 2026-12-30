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

import com.alibaba.cloud.ai.graph.GraphRunnerContext;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyRule;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointDelta.Pending;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointDelta.ReducerId;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Converts checkpoint values between their stored and execution representations. */
public final class CheckpointBlobs {

	private static final String RAW_BYTES = "bytes-v1";

	private static final String APPEND_CODEC = "list-append-v1:";

	private static final String DELTA_CODEC = "reducer-delta-v1:";

	private static final int MAX_APPEND_PARTS = 8;

	private static final Pattern VERSION = Pattern.compile("[0-9a-f]{64}");

	private final CheckpointBlobStore store;

	private final Set<String> keys;

	private final StateSerializer serializer;

	private final String stateCodec;

	private final Set<String> appendKeys;

	private final String appendCodec;

	private final String deltaCodec;

	private final String deltaSegmentCodec;

	private final CheckpointDelta deltas;

	public CheckpointBlobs(CheckpointBlobStore store, Set<String> keys, StateSerializer serializer) {
		this(store, keys, serializer, Set.of());
	}

	public CheckpointBlobs(CheckpointBlobStore store, Set<String> keys, StateSerializer serializer, Set<String> appendKeys) {
		this(store, keys, serializer, appendKeys, Set.of(), Map.of(), List.of(), Set.of());
	}

	public CheckpointBlobs(CheckpointBlobStore store, Set<String> keys, StateSerializer serializer, Set<String> appendKeys,
			Set<String> deltaKeys, Map<String, KeyStrategy> keyStrategies, Set<CheckpointDeltaReducer> readOnlyReducers) {
		this(store, keys, serializer, appendKeys, deltaKeys, keyStrategies, List.of(), readOnlyReducers);
	}

	public CheckpointBlobs(CheckpointBlobStore store, Set<String> keys, StateSerializer serializer, Set<String> appendKeys,
			Set<String> deltaKeys, Map<String, KeyStrategy> keyStrategies, List<KeyStrategyRule> keyStrategyRules,
			Set<CheckpointDeltaReducer> readOnlyReducers) {
		this.store = store;
		this.keys = keys;
		this.serializer = serializer;
		this.stateCodec = "state-v1:" + serializer.contentType();
		this.appendKeys = Set.copyOf(appendKeys);
		this.appendCodec = APPEND_CODEC + serializer.contentType();
		this.deltaCodec = DELTA_CODEC + serializer.contentType();
		this.deltaSegmentCodec = "reducer-inputs-v1:" + serializer.contentType();
		this.deltas = new CheckpointDelta(serializer, deltaKeys, keyStrategies, keyStrategyRules, readOnlyReducers);
	}

	public Map<String, Object> liveValues(Map<String, Object> state) {
		return CheckpointStateValues.live(state, deltas.hasWriters() ? this : null);
	}

	Pending captureDelta(String key, KeyStrategy strategy, Object update, CheckpointStateValues.Deferred previous) {
		if (previous.store() != store || !previous.canTrackDelta() || !deltas.tracks(key)) {
			return null;
		}
		var reference = previous.reference();
		String codec = reference.get("codec");
		if (deltaCodec.equals(codec)) {
			if (!deltas.writer(key).equals(ReducerId.from(reference))
					|| deltaVersions(reference).size() == CheckpointDelta.MAX_PARTS) {
				return null;
			}
		}
		else if (!stateCodec.equals(codec) && !RAW_BYTES.equals(codec)) {
			return null;
		}
		return previous.pending().append(deltas.freeze(key, strategy, update));
	}

	public Writer writer() {
		return new Writer();
	}

	public final class Writer {

		private boolean externalized;

		private final Map<String, byte[]> bodies = new LinkedHashMap<>();

		private final Map<String, List<?>> appendBaselines = new LinkedHashMap<>();

		private long encodedBytes;

		public Map<String, byte[]> bodies() {
			return Map.copyOf(bodies);
		}

		public long encodedBytes() {
			return encodedBytes;
		}

		public boolean externalized() {
			return externalized;
		}

		public StoredValues capture(Map<String, Object> values) {
			return capture(values, true);
		}

		private StoredValues capture(Map<String, Object> values, boolean root) {
			var inline = new LinkedHashMap<String, Object>();
			var references = new LinkedHashMap<String, Map<String, String>>();
			CheckpointStateValues.raw(values).forEach((key, value) -> {
				if (value != null && keys.contains(key)) {
					references.put(key, storeValue(key, value, this, root));
				}
				else if (value instanceof CheckpointStateValues.Deferred deferred) {
					var existing = reusableReference(deferred);
					if (existing != null) {
						references.put(key, existing);
					}
					else {
						inline.put(key, deferred.get());
					}
				}
				else {
					inline.put(key, value);
				}
			});
			externalized |= !references.isEmpty();
			return new StoredValues(inline, references);
		}

		public Map<String, Object> writeTaskValues(Map<String, Object> write) {
			var result = new LinkedHashMap<>(write);
			for (String field : CheckpointWrite.VALUE_FIELDS) {
				if (write.containsKey(field)) {
					var values = capture(values(write.get(field)), false);
					result.put(field, values.inline());
					if (!values.references().isEmpty()) {
						result.put(field + "Refs", values.references());
					}
				}
			}
			return result;
		}

		/** Updates live values only after their checkpoint was committed. */
		public void remember(Map<String, Object> state, Map<String, Map<String, String>> references) {
			CheckpointBlobs.this.remember(state, references, appendBaselines);
		}

	}

	public record StoredValues(Map<String, Object> inline, Map<String, Map<String, String>> references) {
	}

	public record Reference(String namespace, String version) implements Comparable<Reference> {

		static Reference of(Map<String, String> reference) {
			String namespace = reference.get("namespace");
			String version = reference.get("version");
			if (namespace == null || namespace.isBlank() || version == null || version.isBlank()) {
				throw new IllegalStateException("Invalid checkpoint blob reference");
			}
			return new Reference(namespace, version);
		}

		@Override
		public int compareTo(Reference other) {
			int order = namespace.compareTo(other.namespace);
			return order != 0 ? order : version.compareTo(other.version);
		}

	}

	/** Extracts references only from fields owned by the checkpoint codec. */
	public static Set<Reference> references(Checkpoint checkpoint) {
		var result = new LinkedHashSet<Reference>();
		checkpoint.externalValues().values().forEach(reference -> addReferences(reference, result));
		collectTaskReferences(checkpoint.runtimeData(), result);
		return result;
	}

	private static void addReferences(Map<String, String> reference, Set<Reference> references) {
		var base = Reference.of(reference);
		references.add(base);
		for (String part : appendVersions(reference)) {
			references.add(new Reference(base.namespace(), part));
		}
		for (String part : deltaVersions(reference)) {
			references.add(new Reference(base.namespace(), part));
		}
	}

	public static boolean hasTaskReferences(Map<String, Object> runtime) {
		var references = new LinkedHashSet<Reference>();
		collectTaskReferences(runtime, references);
		return !references.isEmpty();
	}

	private static void collectTaskReferences(Map<String, Object> runtime, Set<Reference> references) {
		GraphRunnerContext.mapCheckpointRuntime(runtime, write -> {
			for (String field : CheckpointWrite.VALUE_FIELDS) {
				Object encoded = write.get(field + "Refs");
				if (encoded != null) {
					references(encoded).values().forEach(reference -> addReferences(reference, references));
				}
			}
			return write;
		});
	}

	public Map<String, Object> restore(Map<String, Object> inline, Map<String, Map<String, String>> references,
			CheckpointBlobStore.Reader reader) {
		return restore(inline, references, reader, true);
	}

	private Map<String, Object> restore(Map<String, Object> inline, Map<String, Map<String, String>> references,
			CheckpointBlobStore.Reader reader, boolean root) {
		var state = new LinkedHashMap<>(inline);
		references.forEach((key, reference) -> {
			if (state.containsKey(key)) {
				throw new IllegalStateException("Checkpoint contains both an inline value and a reference for " + key);
			}
			state.put(key, deferred(key, reference, reader, root));
		});
		return root ? liveValues(state) : new CheckpointStateValues(state);
	}

	public Map<String, Object> readTaskValues(Map<String, Object> write, CheckpointBlobStore.Reader reader) {
		var result = new LinkedHashMap<>(write);
		for (String field : CheckpointWrite.VALUE_FIELDS) {
			Object references = result.remove(field + "Refs");
			if (references != null) {
				result.put(field, restore(values(write.get(field)), references(references), reader, false));
			}
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> values(Object value) {
		return (Map<String, Object>) value;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Map<String, String>> references(Object value) {
		return (Map<String, Map<String, String>>) value;
	}

	private Map<String, String> storeValue(String key, Object value, Writer writer, boolean root) {
		boolean trackAppends = root && appendKeys.contains(key);
		Map<String, String> previous = null;
		List<?> baseline = null;
		if (value instanceof CheckpointStateValues.Deferred deferred) {
			var reusable = reusableReference(deferred);
			if (deferred.store() == store) {
				previous = deferred.reference();
				if (reusable != null) {
					return reusable;
				}
				if (root && deltas.tracks(key) && deferred.canTrackDelta() && deferred.pending().bytes() > 0) {
					var delta = storeDelta(key, deferred, writer);
					if (delta != null) {
						return delta;
					}
				}
			}
			value = deferred.get();
			if (previous != null && trackAppends && !deltaCodec.equals(previous.get("codec"))) {
				baseline = deferred.appendBaseline();
			}
		}
		try {
			if (trackAppends && value instanceof List<?> list && list.stream().allMatch(String.class::isInstance)) {
				var current = List.copyOf(list);
				writer.appendBaselines.put(key, current);
				if (baseline != null && current.size() >= baseline.size()
						&& current.subList(0, baseline.size()).equals(baseline)) {
					if (current.size() == baseline.size()) {
						return previous;
					}
					var parts = new ArrayList<>(appendVersions(previous));
					if (parts.size() < MAX_APPEND_PARTS) {
						var tail = new ArrayList<>(current.subList(baseline.size(), current.size()));
						byte[] bytes = serializer.dataToBytes(Map.of("value", tail));
						String version = version(stateCodec, bytes);
						parts.add(version);
						writer.encodedBytes += bytes.length;
						writer.bodies.putIfAbsent(version, bytes);
						return Map.of("namespace", store.namespace(), "version", previous.get("version"),
								"codec", appendCodec, "appendParts", String.join(",", parts));
					}
				}
				value = new ArrayList<>(current);
			}
			String codec = value instanceof byte[] ? RAW_BYTES : stateCodec;
			byte[] bytes = value instanceof byte[] raw ? raw.clone() : serializer.dataToBytes(Map.of("value", value));
			writer.encodedBytes += bytes.length;
			String version = version(codec, bytes);
			var reference = Map.of("namespace", store.namespace(), "version", version, "codec", codec);
			if (!reference.equals(previous)) {
				writer.bodies.putIfAbsent(version, bytes);
			}
			return reference;
		}
		catch (IOException ex) {
			throw new IllegalStateException("Cannot encode external checkpoint key '" + key + "'", ex);
		}
	}

	private Map<String, String> storeDelta(String key, CheckpointStateValues.Deferred value, Writer writer) {
		var previous = value.reference();
		boolean alreadyDelta = deltaCodec.equals(previous.get("codec"));
		var parts = new ArrayList<>(deltaVersions(previous));
		var reducer = deltas.writer(key);
		String baseCodec = alreadyDelta ? previous.get("baseCodec") : previous.get("codec");
		if ((!stateCodec.equals(baseCodec) && !RAW_BYTES.equals(baseCodec))
				|| (alreadyDelta && !reducer.equals(ReducerId.from(previous)))) {
			return null;
		}
		int priorBytes = alreadyDelta ? deltaBytes(previous) : 0;
		int totalBytes = priorBytes + value.pending().bytes();
		if (parts.size() == CheckpointDelta.MAX_PARTS || totalBytes > CheckpointDelta.MAX_BYTES) {
			return null;
		}
		byte[] bytes = value.pending().encode();
		String part = version(deltaSegmentCodec, bytes);
		parts.add(part);
		writer.encodedBytes += bytes.length;
		writer.bodies.putIfAbsent(part, bytes);
		return Map.of("namespace", store.namespace(), "version", previous.get("version"), "codec", deltaCodec,
				"baseCodec", baseCodec, "reducerId", reducer.name(), "reducerVersion", Integer.toString(reducer.version()),
				"deltaParts", String.join(",", parts), "deltaBytes", Integer.toString(totalBytes));
	}

	private Map<String, String> reusableReference(CheckpointStateValues.Deferred value) {
		var reference = value.reusableReference();
		return reference != null && value.store() == store && supportsCodec(reference.get("codec")) ? reference : null;
	}

	/** Remembers a committed reference while preserving any existing live object aliases. */
	private void remember(Map<String, Object> state, Map<String, Map<String, String>> references,
			Map<String, List<?>> appendBaselines) {
		if (state instanceof CheckpointStateValues) {
			var entries = CheckpointStateValues.raw(state);
			references.forEach((key, reference) -> {
				Object current = entries.get(key);
				var exposure = deltas.tracks(key) ? new AtomicBoolean() : null;
				if (current instanceof CheckpointStateValues.Deferred deferred) {
					if (deferred.store() == store && reference.equals(deferred.reusableReference())) {
						return;
					}
					current = deferred.get();
				}
				entries.put(key, new CheckpointStateValues.Deferred(store, reference, () -> load(key, reference, store::get),
						current, appendKeys.contains(key), appendBaselines.get(key), exposure, Pending.EMPTY, false)
					.observeLiveValue());
			});
		}
	}

	private CheckpointStateValues.Deferred deferred(String key, Map<String, String> reference,
			CheckpointBlobStore.Reader reader, boolean root) {
		if (!store.namespace().equals(reference.get("namespace"))) {
			throw new IllegalStateException("Wrong checkpoint blob namespace for key '" + key + "'");
		}
		String codec = reference.get("codec");
		if (!supportsCodec(codec)) {
			throw new IllegalStateException("Unsupported checkpoint blob codec for key '" + key + "': " + codec);
		}
		if (reference.get("version") == null) {
			throw new IllegalStateException("Missing checkpoint blob version for key '" + key + "'");
		}
		appendVersions(reference);
		if (deltaCodec.equals(codec)) {
			deltaVersions(reference);
			deltaBytes(reference);
			deltas.reader(key, ReducerId.from(reference));
		}
		return new CheckpointStateValues.Deferred(store, reference, () -> load(key, reference, reader),
				root && appendKeys.contains(key), root && deltas.tracks(key));
	}

	private boolean supportsCodec(String codec) {
		return RAW_BYTES.equals(codec) || stateCodec.equals(codec) || appendCodec.equals(codec) || deltaCodec.equals(codec);
	}

	private static List<String> deltaVersions(Map<String, String> reference) {
		if (!reference.getOrDefault("codec", "").startsWith(DELTA_CODEC)) {
			return List.of();
		}
		var encoded = reference.getOrDefault("deltaParts", "");
		var parts = List.of(encoded.split(",", -1));
		if (parts.size() > CheckpointDelta.MAX_PARTS || parts.stream().anyMatch(part -> !VERSION.matcher(part).matches())) {
			throw new IllegalStateException("Invalid checkpoint delta part references");
		}
		return parts;
	}

	private static int deltaBytes(Map<String, String> reference) {
		int bytes = Integer.parseInt(reference.get("deltaBytes"));
		if (bytes <= 0 || bytes > CheckpointDelta.MAX_BYTES) {
			throw new IllegalStateException("Invalid checkpoint delta byte count");
		}
		return bytes;
	}

	private static List<String> appendVersions(Map<String, String> reference) {
		if (!reference.getOrDefault("codec", "").startsWith(APPEND_CODEC)) {
			return List.of();
		}
		var encoded = reference.get("appendParts");
		if (encoded != null) {
			var parts = List.of(encoded.split(",", -1));
			if (parts.size() <= MAX_APPEND_PARTS && parts.stream().allMatch(part -> VERSION.matcher(part).matches())) {
				return parts;
			}
		}
		throw new IllegalStateException("Invalid checkpoint append blob references");
	}

	private Object load(String key, Map<String, String> reference, CheckpointBlobStore.Reader reader) {
		String codec = reference.get("codec");
		String base = reference.get("version");
		if (deltaCodec.equals(codec)) {
			return loadDelta(key, reference, reader);
		}
		if (!appendCodec.equals(codec)) {
			return loadBody(key, codec, base, reader);
		}
		var parts = appendVersions(reference);
		var values = new ArrayList<String>();
		appendBody(values, loadBody(key, stateCodec, base, reader), key);
		for (String part : parts) {
			appendBody(values, loadBody(key, stateCodec, part, reader), key);
		}
		return values;
	}

	private Object loadDelta(String key, Map<String, String> reference, CheckpointBlobStore.Reader reader) {
		String baseCodec = reference.get("baseCodec");
		if (!stateCodec.equals(baseCodec) && !RAW_BYTES.equals(baseCodec)) {
			throw new IllegalStateException("Invalid checkpoint delta base codec for key '" + key + "'");
		}
		var strategy = deltas.reader(key, ReducerId.from(reference));
		Object value = loadBody(key, baseCodec, reference.get("version"), reader);
		int remaining = deltaBytes(reference);
		try {
			for (String part : deltaVersions(reference)) {
				byte[] bytes = checkedBody(key, deltaSegmentCodec, part, reader);
				remaining -= bytes.length;
				if (remaining < 0) {
					throw new IllegalStateException("Invalid checkpoint delta size for key '" + key + "'");
				}
				value = deltas.replay(key, strategy, value, bytes);
			}
			if (remaining != 0 || value == null) {
				throw new IllegalStateException("Invalid checkpoint delta result for key '" + key + "'");
			}
			return value;
		}
		catch (IOException | ClassNotFoundException ex) {
			throw new IllegalStateException("Cannot replay checkpoint delta for key '" + key + "'", ex);
		}
	}

	private static void appendBody(List<String> values, Object body, String key) {
		if (!(body instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
			throw new IllegalStateException("Invalid checkpoint append blob for key '" + key + "'");
		}
		for (Object element : list) {
			values.add((String) element);
		}
	}

	private Object loadBody(String key, String codec, String version, CheckpointBlobStore.Reader reader) {
		byte[] bytes = checkedBody(key, codec, version, reader);
		try {
			if (RAW_BYTES.equals(codec)) {
				return bytes;
			}
			Object value = serializer.dataFromBytes(bytes).get("value");
			if (value == null) {
				throw new IllegalStateException("Missing value in checkpoint blob for key '" + key + "'");
			}
			return value;
		}
		catch (IOException | ClassNotFoundException ex) {
			throw new IllegalStateException("Cannot decode external checkpoint key '" + key + "'", ex);
		}
	}

	private static byte[] checkedBody(String key, String codec, String version, CheckpointBlobStore.Reader reader) {
		byte[] bytes = reader.get(version);
		if (!version.equals(version(codec, bytes))) {
			throw new IllegalStateException("Checkpoint blob checksum mismatch for key '" + key + "'");
		}
		return bytes;
	}

	private static String version(String codec, byte[] data) {
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			digest.update(codec.getBytes(StandardCharsets.UTF_8));
			digest.update((byte) 0);
			return HexFormat.of().formatHex(digest.digest(data));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is unavailable", ex);
		}
	}

}
