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
package com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue;

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.PREFIX;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.bytes;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.component;

/** Versioned, immutable checkpoint bodies in a transactional key/value database. */
public class KeyValueCheckpointBlobStore implements CheckpointBlobStore, CheckpointStorage.GarbageCollector {

	private static final Logger logger = LoggerFactory.getLogger(KeyValueCheckpointBlobStore.class);

	private static final Duration RUN_LIFETIME = Duration.ofMinutes(2);

	private static final int FILE_VERSION_READ_BATCH_SIZE = 64;

	protected static final Duration DEFAULT_SNAPSHOT_LIFETIME = Duration.ofMinutes(15);

	private final CheckpointKeyValueDatabase database;

	private final String namespace;

	private final MeterRegistry meters;

	private final Duration snapshotLifetime;

	protected KeyValueCheckpointBlobStore(CheckpointKeyValueDatabase database, String namespace) {
		this(database, namespace, Metrics.globalRegistry, DEFAULT_SNAPSHOT_LIFETIME);
	}

	protected KeyValueCheckpointBlobStore(CheckpointKeyValueDatabase database, String namespace, MeterRegistry meters,
			Duration snapshotLifetime) {
		this.database = Objects.requireNonNull(database, "database");
		this.namespace = Objects.requireNonNull(namespace, "namespace");
		this.meters = Objects.requireNonNull(meters, "meters");
		this.snapshotLifetime = Objects.requireNonNull(snapshotLifetime, "snapshotLifetime");
		if (namespace.isBlank() || !namespace.equals(namespace.strip()) || namespace.length() > 191) {
			throw new IllegalArgumentException(
					"checkpoint blob namespace must contain 1 to 191 characters without surrounding whitespace");
		}
		if (snapshotLifetime.toMillis() <= 0) {
			throw new IllegalArgumentException("Checkpoint snapshot lifetime must be positive");
		}
	}

	public final boolean sharesTransactionWith(CheckpointKeyValueDatabase other) {
		return database.sharesTransactionWith(other);
	}

	@Override
	public String namespace() {
		return namespace;
	}

	@Override
	public boolean requiresManagedSaver() {
		return true;
	}

	@Override
	public void putIfAbsent(String version, byte[] body) {
		Objects.requireNonNull(body, "body");
		database.transaction(tx -> ensureVersion(tx, new Reference(namespace, version), body));
	}

	@Override
	public byte[] get(String version) {
		return read(version, null);
	}

	private byte[] read(String version, String lease) {
		var ref = new Reference(namespace, version);
		validateVersion(version);
		long started = System.nanoTime();
		boolean success = false;
		try {
			byte[] stored = readStored(ref, lease);
			byte[] result = Arrays.copyOfRange(stored, 1, stored.length);
			meters.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").increment(result.length);
			success = true;
			return result;
		}
		catch (RuntimeException ex) {
			meters
				.counter("spring.ai.alibaba.checkpoint.blob.missing", "operation",
						lease == null ? "read" : "leased_read")
				.increment();
			throw new IllegalStateException("Cannot read checkpoint body " + version, ex);
		}
		finally {
			observeBlob("read", started, success);
		}
	}

	protected byte[] readStored(Reference ref, String lease) {
		return database.transaction(tx -> {
			var version = tx.get(versionKey(ref), Version.class);
			if (version == null) {
				throw new IllegalStateException("Missing checkpoint body");
			}
			if (lease != null && (tx.get(readLeaseKey(lease)) == null || !version.pins().contains(lease))) {
				throw new IllegalStateException("Checkpoint body lease has expired or was not pinned");
			}
			byte[] payload = tx.get(bodyKey(ref));
			if (payload == null || payload.length != version.size() + 1L) {
				throw new IllegalStateException("Missing or invalid checkpoint payload");
			}
			return payload;
		});
	}

	protected static String versionPrefix(String namespace) {
		return PREFIX + "version:" + component(namespace) + ":";
	}

	protected static String versionKey(Reference ref) {
		validateVersion(ref.version());
		return versionPrefix(ref.namespace()) + component(ref.version());
	}

	private static void validateVersion(String version) {
		if (Objects.requireNonNull(version, "version").isBlank() || version.length() > 64) {
			throw new IllegalArgumentException("Invalid checkpoint body version");
		}
	}

	protected static String bodyKey(Reference ref) {
		return PREFIX + "body:" + component(ref.namespace()) + ":" + component(ref.version());
	}

	protected static String readLeaseKey(String lease) {
		return PREFIX + "read-lease:" + lease;
	}

	private String modeKey() {
		return PREFIX + "gc-mode:" + component(namespace);
	}

	private void requireNamespace(Reference ref) {
		if (!namespace.equals(ref.namespace())) {
			throw new IllegalArgumentException("Checkpoint body belongs to a different namespace");
		}
	}

	private int ensureVersion(CheckpointKeyValueDatabase.Txn tx, Reference ref, byte[] body) {
		var key = versionKey(ref);
		var current = tx.get(key, Version.class);
		if (current != null) {
			requirePayload(tx, ref, current);
			if (current.orphanedAt() != null) {
				tx.put(key, new Version(current.size(), current.references(), current.pins(), null, current.version()));
			}
			return -1;
		}
		if (body == null) {
			meters.counter("spring.ai.alibaba.checkpoint.blob.missing", "operation", "write").increment();
			throw new IllegalStateException("Missing checkpoint body " + ref.version());
		}
		var payload = new byte[body.length + 1];
		payload[0] = 1; // Empty strings are used only for logically removed values.
		System.arraycopy(body, 0, payload, 1, body.length);
		tx.put(bodyKey(ref), payload);
		tx.put(key, new Version(body.length, 0, Set.of(), null, ref.version()));
		return body.length;
	}

	private static void requirePayload(CheckpointKeyValueDatabase.Txn tx, Reference ref, Version version) {
		if (tx.length(bodyKey(ref)) != version.size() + 1L) {
			throw new IllegalStateException("Invalid or missing checkpoint payload: " + ref.version());
		}
	}

	WriteStats ensureVersions(CheckpointKeyValueDatabase.Txn tx, Collection<Reference> refs,
			Map<String, byte[]> bodies) {
		long inserted = 0;
		int reused = 0;
		int deduplicated = 0;
		for (var ref : refs.stream().sorted().toList()) {
			requireNamespace(ref);
			var body = bodies.get(ref.version());
			int written = ensureVersion(tx, ref, body);
			inserted += Math.max(written, 0);
			if (body == null) {
				reused++;
			}
			else if (written < 0) {
				deduplicated++;
			}
		}
		return new WriteStats(inserted, reused, deduplicated);
	}

	static void adjustReferences(CheckpointKeyValueDatabase.Txn tx, Set<Reference> previous, Set<Reference> updated) {
		for (var ref : previous) {
			if (!updated.contains(ref)) {
				adjustReference(tx, ref, -1);
			}
		}
		for (var ref : updated) {
			if (!previous.contains(ref)) {
				adjustReference(tx, ref, 1);
			}
		}
	}

	private static void adjustReference(CheckpointKeyValueDatabase.Txn tx, Reference ref, int delta) {
		String key = versionKey(ref);
		var current = tx.get(key, Version.class);
		if (current == null || current.references() + delta < 0) {
			throw new IllegalStateException("Missing or invalid checkpoint reference: " + ref.version());
		}
		tx.put(key, new Version(current.size(), current.references() + delta, current.pins(), null, current.version()));
	}

	private record Version(int size, long references, Set<String> pins, Long orphanedAt, String version) {
	}

	record WriteStats(long insertedBytes, int reused, int deduplicated) {
	}

	void observeWrite(long started, int checkpointBytes, long encodedBytes, WriteStats stats) {
		observe("commit", started, stats != null);
		if (stats != null) {
			meters.summary("spring.ai.alibaba.checkpoint.encoded.bytes").record(checkpointBytes);
			meters.summary("spring.ai.alibaba.checkpoint.blob.encoded.bytes").record(encodedBytes);
			meters.counter("spring.ai.alibaba.checkpoint.blob.inserted.bytes").increment(stats.insertedBytes());
			meters.counter("spring.ai.alibaba.checkpoint.blob.reused", "kind", "reference").increment(stats.reused());
			meters.counter("spring.ai.alibaba.checkpoint.blob.reused", "kind", "content")
				.increment(stats.deduplicated());
		}
	}

	void observe(String operation, long started, boolean success) {
		meters
			.timer("spring.ai.alibaba.checkpoint." + operation, "backend", database.label(), "result",
					success ? "success" : "failure")
			.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
	}

	private void observeBlob(String operation, long started, boolean success) {
		meters.timer("spring.ai.alibaba.checkpoint.blob." + operation, "result", success ? "success" : "failure")
			.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
	}

	ReadLease openRunLease(boolean resume) {
		var lease = new ReadLease(resume);
		lease.activate(RUN_LIFETIME);
		lease.renewal = Flux.interval(RUN_LIFETIME.dividedBy(3))
			.onBackpressureDrop()
			.concatMap(ignored -> Mono.fromCallable(() -> lease.renew(RUN_LIFETIME))
				.subscribeOn(Schedulers.boundedElastic()))
			.takeWhile(Boolean::booleanValue)
			.subscribe(ignored -> {
			}, ex -> logger.warn("checkpoint body lease renewal stopped", ex));
		return lease;
	}

	ReadLease viewLease() {
		return new ReadLease(false);
	}

	boolean ownsRunLease(CheckpointStorage.ReadLease lease) {
		return lease instanceof ReadLease redis && redis.owner() == this && redis.renewal != null
				&& !redis.closed.get();
	}

	final class ReadLease implements CheckpointStorage.ReadLease {

		private final String id = UUID.randomUUID().toString();

		private final AtomicBoolean closed = new AtomicBoolean();

		private final AtomicLong reads = new AtomicLong();

		private final AtomicLong bytesRead = new AtomicLong();

		private final boolean resume;

		private boolean activated;

		private volatile boolean pinned;

		private Disposable renewal;

		private ReadLease(boolean resume) {
			this.resume = resume;
		}

		private KeyValueCheckpointBlobStore owner() {
			return KeyValueCheckpointBlobStore.this;
		}

		private synchronized void activate(Duration lifetime) {
			if (!activated) {
				if (!database.claimLease(readLeaseKey(id), bytes(id), lifetime)) {
					throw new IllegalStateException("Cannot allocate checkpoint body lease");
				}
				activated = true;
			}
		}

		private synchronized void activateSnapshot(CheckpointKeyValueDatabase.Txn tx) {
			if (!activated) {
				database.claimSnapshot(tx, readLeaseKey(id), bytes(id), snapshotLifetime);
				activated = true;
			}
		}

		void pin(CheckpointKeyValueDatabase.Txn tx, Collection<Reference> refs) {
			activateSnapshot(tx);
			if (tx.get(readLeaseKey(id)) == null) {
				meters.counter("spring.ai.alibaba.checkpoint.blob.lease.expired", "operation", "pin").increment();
				throw new IllegalStateException("checkpoint snapshot lease expired, refresh the snapshot");
			}
			for (var ref : refs.stream().sorted().toList()) {
				requireNamespace(ref);
				String key = versionKey(ref);
				var current = tx.get(key, Version.class);
				if (current == null) {
					meters.counter("spring.ai.alibaba.checkpoint.blob.references.failed", "operation", "pin")
						.increment();
					throw new IllegalStateException("Cannot pin missing checkpoint body " + ref.version());
				}
				requirePayload(tx, ref, current);
				if (!current.pins().contains(id) || current.orphanedAt() != null) {
					var pins = new LinkedHashSet<>(current.pins());
					if (pins.size() >= 64 && pins.size() % 64 == 0) {
						pins.removeIf(candidate -> tx.get(readLeaseKey(candidate)) == null);
					}
					pins.add(id);
					tx.put(key, new Version(current.size(), current.references(), pins, null, current.version()));
				}
			}
			pinned |= !refs.isEmpty();
		}

		private boolean renew(Duration lifetime) {
			try {
				return database.renewLease(readLeaseKey(id), bytes(id), lifetime);
			}
			catch (RuntimeException ex) {
				logger.warn("Could not renew checkpoint body lease", ex);
				return true;
			}
		}

		@Override
		public byte[] get(String version) {
			reads.incrementAndGet();
			byte[] body = read(version, id);
			bytesRead.addAndGet(body.length);
			return body;
		}

		@Override
		public void close() {
			if (renewal == null || !closed.compareAndSet(false, true)) {
				return;
			}
			renewal.dispose();
			try {
				if (pinned) {
					renew(snapshotLifetime);
				}
				else {
					database.releaseLease(readLeaseKey(id), bytes(id));
				}
			}
			catch (RuntimeException ex) {
				logger.warn("Could not close checkpoint body lease", ex);
			}
			if (resume) {
				meters.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").record(reads.get());
				meters.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").record(bytesRead.get());
			}
		}

	}

	@Override
	public void setDeletionEnabled(boolean enabled) {
		database.transaction(tx -> {
			tx.put(modeKey(), enabled);
			return null;
		});
	}

	private boolean deletionEnabled(CheckpointKeyValueDatabase.Txn tx) {
		return Boolean.TRUE.equals(tx.get(modeKey(), Boolean.class));
	}

	private Set<String> livePins(CheckpointKeyValueDatabase.Txn tx, Version version) {
		var live = new LinkedHashSet<String>();
		for (String pin : version.pins()) {
			if (tx.get(readLeaseKey(pin)) != null) {
				live.add(pin);
			}
		}
		return live;
	}

	@Override
	public CheckpointStorage.GarbageCollector.Result collectGarbage(Duration grace, int batchSize) {
		Objects.requireNonNull(grace, "grace");
		if (grace.isNegative() || batchSize <= 0) {
			throw new IllegalArgumentException(
					"Checkpoint GC requires a nonnegative grace period and a positive batch size");
		}
		long started = System.nanoTime();
		boolean success = false;
		try {
			boolean enabled = database.transaction(this::deletionEnabled);
			long now = database.nowMillis();
			var candidates = collectCandidates();

			candidates.sort(Comparator.comparing(candidate -> candidate.version().orphanedAt(),
					Comparator.nullsLast(Comparator.naturalOrder())));
			long cutoff = now - grace.toMillis();
			long deleted = 0;
			long deletedBytes = 0;
			for (var candidate : candidates.stream()
				.filter(item -> item.version().orphanedAt() == null || enabled && item.version().orphanedAt() <= cutoff)
				.limit(batchSize)
				.toList()) {
				int bytes = sweep(candidate.key(), cutoff, enabled);
				if (bytes >= 0) {
					deleted++;
					deletedBytes += bytes;
				}
			}

			long candidateBytes = candidates.stream().mapToLong(item -> item.version().size()).sum();
			long oldest = candidates.stream()
				.map(item -> item.version().orphanedAt())
				.filter(Objects::nonNull)
				.mapToLong(mark -> Math.max(0, (now - mark) / 1000))
				.max()
				.orElse(0);
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.candidates").record(candidates.size());
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.candidate.bytes").record(candidateBytes);
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.oldest.seconds").record(oldest);
			meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted").increment(deleted);
			meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted.bytes").increment(deletedBytes);
			success = true;
			return gcResult(enabled, candidates.size(), candidateBytes, oldest, deleted, deletedBytes);
		}
		finally {
			observeBlob("gc", started, success);
		}
	}

	private List<Candidate> collectCandidates() {
		var candidates = new ArrayList<Candidate>();
		var keys = database.scan(versionPrefix(namespace));
		if (database instanceof FileCheckpointDatabase) {
			// The scan returns distinct manifest keys. Limit each read transaction
			// so it can share a manifest load without holding the lock for all keys.
			var iterator = keys.iterator();
			while (iterator.hasNext()) {
				var batch = new ArrayList<String>(FILE_VERSION_READ_BATCH_SIZE);
				while (batch.size() < FILE_VERSION_READ_BATCH_SIZE && iterator.hasNext()) {
					batch.add(iterator.next());
				}
				var eligible = database.transaction(tx -> batch.stream()
					.map(key -> readCandidate(tx, key))
					.filter(Objects::nonNull)
					.toList());
				candidates.addAll(eligible);
			}
		}
		else {
			var seen = new HashSet<String>();
			for (String key : keys) {
				if (seen.add(key)) {
					var candidate = database.transaction(tx -> readCandidate(tx, key));
					if (candidate != null) {
						candidates.add(candidate);
					}
				}
			}
		}
		return candidates;
	}

	private Candidate readCandidate(CheckpointKeyValueDatabase.Txn tx, String key) {
		var version = tx.get(key, Version.class);
		return version == null || version.references() != 0 || !livePins(tx, version).isEmpty() ? null
				: new Candidate(key, version);
	}

	private int sweep(String key, long cutoff, boolean allowDeletion) {
		return database.transaction(tx -> {
			var current = tx.get(key, Version.class);
			if (current == null || current.references() != 0 || !livePins(tx, current).isEmpty()) {
				return -1;
			}
			if (current.orphanedAt() == null) {
				tx.put(key, new Version(current.size(), 0, Set.of(), database.nowMillis(), current.version()));
				return -1;
			}
			if (!allowDeletion || current.orphanedAt() > cutoff || !deletionEnabled(tx)) {
				return -1;
			}
			tx.remove(bodyKey(new Reference(namespace, current.version())));
			tx.remove(key);
			return current.size();
		});
	}

	private record Candidate(String key, Version version) {
	}

	protected Result gcResult(boolean enabled, long candidates, long candidateBytes, long oldest, long deleted,
			long deletedBytes) {
		return new GcResult(enabled, candidates, candidateBytes, oldest, deleted, deletedBytes);
	}

	private record GcResult(boolean deletionEnabled, long candidates, long candidateBytes, long oldestCandidateSeconds,
			long deleted, long deletedBytes) implements Result {
	}

	@Override
	public Disposable scheduleGarbageCollection(Duration interval, Duration grace, int batchSize) {
		if (interval.toMillis() <= 0 || grace.isNegative() || batchSize <= 0) {
			throw new IllegalArgumentException("Invalid checkpoint GC schedule");
		}
		return Flux.interval(interval)
			.onBackpressureDrop()
			.concatMap(ignored -> Mono.fromCallable(() -> collectGarbage(grace, batchSize))
				.subscribeOn(Schedulers.boundedElastic())
				.onErrorResume(ex -> {
					logger.warn("checkpoint body collection failed", ex);
					return Mono.empty();
				}))
			.subscribe();
	}

}
