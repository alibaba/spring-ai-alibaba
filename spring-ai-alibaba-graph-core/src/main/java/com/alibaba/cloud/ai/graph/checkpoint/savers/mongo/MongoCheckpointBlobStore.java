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
package com.alibaba.cloud.ai.graph.checkpoint.savers.mongo;

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.mongodb.MongoException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Binary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import static com.mongodb.client.model.Aggregates.limit;
import static com.mongodb.client.model.Aggregates.match;
import static com.mongodb.client.model.Aggregates.sort;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Sorts.descending;
import static com.mongodb.client.model.Sorts.orderBy;

/** Immutable, transactionally published checkpoint bodies on a MongoDB replica set. */
public final class MongoCheckpointBlobStore implements CheckpointBlobStore, CheckpointStorage.GarbageCollector {

	private static final Logger logger = LoggerFactory.getLogger(MongoCheckpointBlobStore.class);

	private static final int CHUNK_BYTES = 4 * 1024 * 1024;
	private static final Duration RUN_LEASE_LIFETIME = Duration.ofMinutes(2);
	private static final Duration DEFAULT_SNAPSHOT_LIFETIME = Duration.ofMinutes(15);

	private final MongoCheckpointDatabase database;
	private final String namespace;
	private final MeterRegistry meters;
	private final Duration snapshotLifetime;

	public MongoCheckpointBlobStore(MongoClient client, String namespace) {
		this(client, MongoSaver.DB_NAME, namespace);
	}

	public MongoCheckpointBlobStore(MongoClient client, String databaseName, String namespace) {
		this(client, databaseName, namespace, Metrics.globalRegistry, DEFAULT_SNAPSHOT_LIFETIME);
	}

	public MongoCheckpointBlobStore(MongoClient client, String databaseName, String namespace, MeterRegistry meters,
			Duration snapshotLifetime) {
		this.database = new MongoCheckpointDatabase(client, databaseName);
		this.namespace = Objects.requireNonNull(namespace, "namespace");
		this.meters = Objects.requireNonNull(meters, "meters");
		this.snapshotLifetime = Objects.requireNonNull(snapshotLifetime, "snapshotLifetime");
		if (namespace.isBlank() || !namespace.equals(namespace.strip()) || namespace.length() > 191) {
			throw new IllegalArgumentException("MongoDB checkpoint blob namespace must contain 1 to 191 characters without surrounding whitespace");
		}
		if (snapshotLifetime.toMillis() <= 0) {
			throw new IllegalArgumentException("Checkpoint snapshot lifetime must be positive");
		}
	}

	MongoCheckpointDatabase database() {
		return database;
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
		database.transaction(session -> ensureVersion(session, version, body));
	}

	@Override
	public byte[] get(String version) {
		return read(version, null);
	}

	private byte[] read(String version, String lease) {
		long started = System.nanoTime();
		boolean success = false;
		try {
			byte[] bytes = database.transaction(session -> readBody(session, version, lease));
			meters.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").increment(bytes.length);
			success = true;
			return bytes;
		}
		finally {
			observeBlob("read", started, success);
		}
	}

	private byte[] readBody(ClientSession session, String version, String lease) {
		var key = key(version);
		if (lease != null) {
			requireLease(session, lease, false);
			if (database.pins.find(session, eq("_id", pinKey(lease, key))).projection(include("_id")).first() == null) {
				throw new IllegalStateException("MongoDB checkpoint snapshot did not pin body " + version);
			}
		}
		var header = database.versions.find(session, eq("_id", key)).first();
		if (header == null) {
			meters.counter("spring.ai.alibaba.checkpoint.blob.missing", "operation", lease == null ? "read" : "leased_read")
				.increment();
			throw new IllegalStateException("MongoDB checkpoint body is missing: " + version);
		}
		byte[] body = new byte[header.getInteger("size")];
		int offset = 0;
		int part = 0;
		try (var cursor = database.chunks.find(session, eq("body", key)).sort(ascending("part")).iterator()) {
			while (cursor.hasNext()) {
				var row = cursor.next();
				byte[] chunk = row.get("data", Binary.class).getData();
				if (row.getInteger("part") != part || chunk.length != Math.min(CHUNK_BYTES, body.length - offset)) {
					throw new IllegalStateException("Invalid MongoDB checkpoint body chunk: " + version);
				}
				System.arraycopy(chunk, 0, body, offset, chunk.length);
				offset += chunk.length;
				part++;
			}
		}
		if (offset != body.length || part != header.getInteger("parts")) {
			throw new IllegalStateException("Incomplete MongoDB checkpoint body: " + version);
		}
		return body;
	}

	static Document key(Reference reference) {
		return key(reference.namespace(), reference.version());
	}

	private Document key(String version) {
		return key(namespace, version);
	}

	private static Document key(String namespace, String version) {
		Objects.requireNonNull(version, "version");
		if (version.isBlank() || version.length() > 64) {
			throw new IllegalArgumentException("Invalid MongoDB checkpoint body version");
		}
		return new Document("namespace", namespace).append("version", version);
	}

	private static Document pinKey(String lease, Document key) {
		return new Document("leaseId", lease).append("body", key);
	}

	private int ensureVersion(ClientSession session, String version, byte[] body) {
		var key = key(version);
		if (touch(session, key, true) != null) {
			return -1;
		}
		if (body == null) {
			meters.counter("spring.ai.alibaba.checkpoint.blob.missing", "operation", "write").increment();
			throw new IllegalStateException("Missing MongoDB checkpoint body " + version);
		}

		var chunks = new ArrayList<Document>();
		for (int offset = 0; offset < body.length;) {
			int end = offset + Math.min(CHUNK_BYTES, body.length - offset);
			chunks.add(new Document("body", key).append("part", chunks.size())
				.append("data", new Binary(Arrays.copyOfRange(body, offset, end))));
			offset = end;
		}
		MongoCheckpointDatabase.retryMetadataInsert(() -> database.versions.insertOne(session,
				new Document("_id", key).append("size", body.length).append("parts", chunks.size())));
		if (!chunks.isEmpty()) {
			database.chunks.insertMany(session, chunks);
		}
		return body.length;
	}

	private void requireNamespace(Reference reference) {
		if (!namespace.equals(reference.namespace())) {
			throw new IllegalArgumentException("Checkpoint body belongs to a different MongoDB namespace");
		}
	}

	/**
	 * MongoDB snapshot reads alone permit write skew. Publication, read protection and
	 * deletion all update the same small version document to force a write conflict.
	 */
	private Document touch(ClientSession session, Document key, boolean clearMark) {
		var fence = Updates.inc("fence", 1L);
		return database.versions.findOneAndUpdate(session, eq("_id", key),
				clearMark ? Updates.combine(fence, Updates.unset("orphanedAt")) : fence);
	}

	WriteStats ensureVersions(ClientSession session, Collection<Reference> refs, Map<String, byte[]> bodies) {
		long insertedBytes = 0;
		int reused = 0;
		int deduplicated = 0;
		for (var ref : refs.stream().sorted().toList()) {
			requireNamespace(ref);
			byte[] body = bodies.get(ref.version());
			int written = ensureVersion(session, ref.version(), body);
			insertedBytes += Math.max(0, written);
			if (body == null) {
				reused++;
			}
			else if (written < 0) {
				deduplicated++;
			}
		}
		return new WriteStats(insertedBytes, reused, deduplicated);
	}

	record WriteStats(long insertedBytes, int reused, int deduplicated) {
	}

	void observeWrite(long started, long checkpointBytes, long encodedBytes, WriteStats stats) {
		observe("commit", started, stats != null);
		if (stats != null) {
			meters.summary("spring.ai.alibaba.checkpoint.encoded.bytes").record(checkpointBytes);
			meters.summary("spring.ai.alibaba.checkpoint.blob.encoded.bytes").record(encodedBytes);
			meters.counter("spring.ai.alibaba.checkpoint.blob.inserted.bytes").increment(stats.insertedBytes());
			meters.counter("spring.ai.alibaba.checkpoint.blob.reused", "kind", "reference").increment(stats.reused());
			meters.counter("spring.ai.alibaba.checkpoint.blob.reused", "kind", "content").increment(stats.deduplicated());
		}
	}

	void observe(String operation, long started, boolean success) {
		meters.timer("spring.ai.alibaba.checkpoint." + operation, "backend", "mongodb", "result",
				success ? "success" : "failure").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
	}

	private void observeBlob(String operation, long started, boolean success) {
		meters.timer("spring.ai.alibaba.checkpoint.blob." + operation, "result", success ? "success" : "failure")
			.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
	}

	ReadLease openRunLease(boolean resume) {
		var lease = new ReadLease(resume);
		database.transaction(session -> {
			lease.create(session, RUN_LEASE_LIFETIME);
			return null;
		});
		lease.renewal = Flux.interval(RUN_LEASE_LIFETIME.dividedBy(3)).onBackpressureDrop()
			.concatMap(ignored -> Mono.fromCallable(() -> lease.renew(RUN_LEASE_LIFETIME))
				.subscribeOn(Schedulers.boundedElastic()))
			.takeWhile(Boolean::booleanValue)
			.subscribe(ignored -> { }, ex -> logger.warn("MongoDB checkpoint body lease renewal stopped", ex));
		return lease;
	}

	ReadLease viewLease(ClientSession session) {
		var lease = new ReadLease(false);
		lease.create(session, snapshotLifetime);
		return lease;
	}

	boolean ownsRunLease(CheckpointStorage.ReadLease lease) {
		return lease instanceof ReadLease mongo && mongo.owner() == this && mongo.renewal != null && !mongo.closed.get();
	}

	private void requireLease(ClientSession session, String id, boolean pin) {
		var live = and(eq("_id", id), MongoCheckpointDatabase.unexpired("expiresAt"));
		boolean found = pin
				? database.leases.updateOne(session, live, Updates.inc("fence", 1L)).getMatchedCount() == 1
				: database.leases.find(session, live).projection(include("_id")).first() != null;
		if (!found) {
			meters.counter("spring.ai.alibaba.checkpoint.blob.lease.expired", "operation", pin ? "pin" : "read")
				.increment();
			throw new IllegalStateException("MongoDB checkpoint snapshot lease expired, refresh the snapshot");
		}
	}

	final class ReadLease implements CheckpointStorage.ReadLease {

		private final String id = UUID.randomUUID().toString();
		private final AtomicLong reads = new AtomicLong();
		private final AtomicLong bytes = new AtomicLong();
		private final AtomicBoolean closed = new AtomicBoolean();

		private final boolean resume;
		private volatile boolean pinned;
		private Disposable renewal;

		private ReadLease(boolean resume) {
			this.resume = resume;
		}

		private MongoCheckpointBlobStore owner() {
			return MongoCheckpointBlobStore.this;
		}

		private void create(ClientSession session, Duration lifetime) {
			var deadline = new Document("expiresAt", MongoCheckpointDatabase.expiry(lifetime));
			database.leases.updateOne(session, eq("_id", id), List.of(new Document("$set", deadline)),
					new UpdateOptions().upsert(true));
		}

		void pin(ClientSession session, Collection<Reference> refs) {
			requireLease(session, id, true);
			for (var ref : refs.stream().sorted().toList()) {
				requireNamespace(ref);
				var key = key(ref);
				if (touch(session, key, true) == null) {
					meters.counter("spring.ai.alibaba.checkpoint.blob.references.failed", "operation", "pin").increment();
					throw new IllegalStateException("Cannot pin missing MongoDB checkpoint body " + ref.version());
				}
				database.pins.updateOne(session, eq("_id", pinKey(id, key)),
						Updates.combine(Updates.setOnInsert("leaseId", id), Updates.setOnInsert("body", key)),
						new UpdateOptions().upsert(true));
			}
			pinned |= !refs.isEmpty();
		}

		private boolean renew(Duration lifetime) {
			try {
				return database.leases.updateOne(and(eq("_id", id), MongoCheckpointDatabase.unexpired("expiresAt")),
						List.of(new Document("$set", new Document("expiresAt", MongoCheckpointDatabase.expiry(lifetime)))))
					.getMatchedCount() == 1;
			}
			catch (MongoException ex) {
				logger.warn("Could not renew MongoDB checkpoint body lease", ex);
				return true;
			}
		}

		@Override
		public byte[] get(String version) {
			reads.incrementAndGet();
			byte[] body = read(version, id);
			bytes.addAndGet(body.length);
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
					// Result snapshots may be inspected after the run ends.
					renew(snapshotLifetime);
				}
				else {
					database.leases.deleteOne(eq("_id", id));
				}
			}
			catch (MongoException ex) {
				logger.warn("Could not close MongoDB checkpoint body lease", ex);
			}
			if (resume) {
				meters.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").record(reads.get());
				meters.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").record(bytes.get());
			}
		}

	}

	@Override
	public void setDeletionEnabled(boolean enabled) {
		database.collectionModes.updateOne(eq("_id", namespace), Updates.set("enabled", enabled),
				new UpdateOptions().upsert(true));
	}

	private boolean deletionEnabled() {
		return database.collectionModes.find(and(eq("_id", namespace), eq("enabled", true)))
			.projection(include("_id")).first() != null;
	}

	@Override
	public GcResult collectGarbage(Duration grace, int batchSize) {
		Objects.requireNonNull(grace, "grace");
		if (grace.isNegative() || batchSize <= 0) {
			throw new IllegalArgumentException("Checkpoint GC requires a nonnegative grace period and a positive batch size");
		}
		long started = System.nanoTime();
		boolean success = false;
		try {
			expireLeases(batchSize);
			boolean enabled = deletionEnabled();
			var stats = candidateStats();
			long deleted = 0;
			long deletedBytes = 0;
			var eligible = eligible(grace, enabled);
			var pipeline = candidates(eligible);
			// Process eligible orphan marks first, then unmarked candidates. The
			// transaction rechecks each candidate after locking its version document.
			var marked = new Document("$eq", List.of(new Document("$type", "$orphanedAt"), "date"));
			pipeline.add(new Document("$set", new Document("marked", marked)));
			pipeline.add(sort(orderBy(descending("marked"), ascending("orphanedAt", "_id.version"))));
			pipeline.add(limit(batchSize));
			for (var candidate : database.versions.aggregate(pipeline)) {
				long bytes = sweep(candidate.get("_id", Document.class), grace, enabled);
				if (bytes >= 0) {
					deleted++;
					deletedBytes += bytes;
				}
			}
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.candidates").record(stats.count());
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.candidate.bytes").record(stats.bytes());
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.oldest.seconds").record(stats.oldestSeconds());
			meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted").increment(deleted);
			meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted.bytes").increment(deletedBytes);
			success = true;
			return new GcResult(enabled, stats.count(), stats.bytes(), stats.oldestSeconds(), deleted, deletedBytes);
		}
		finally {
			observeBlob("gc", started, success);
		}
	}

	private void expireLeases(int batchSize) {
		var expired = MongoCheckpointDatabase.olderThan("expiresAt", Duration.ZERO);
		for (var lease : database.leases.find(expired).sort(ascending("expiresAt")).projection(include("_id")).limit(batchSize)) {
			String id = lease.getString("_id");
			database.transaction(session -> {
				if (database.leases.deleteOne(session, and(eq("_id", id), expired)).getDeletedCount() == 1) {
					database.pins.deleteMany(session, eq("leaseId", id));
				}
				return null;
			});
		}
	}

	private static Bson eligible(Duration grace, boolean enabled) {
		var unmarked = eq("orphanedAt", null);
		return enabled ? or(unmarked, MongoCheckpointDatabase.olderThan("orphanedAt", grace)) : unmarked;
	}

	private ArrayList<Bson> candidates(Bson eligible) {
		var filter = eq("_id.namespace", namespace);
		var pipeline = new ArrayList<Bson>();
		pipeline.add(match(eligible == null ? filter : and(filter, eligible)));
		pipeline.add(lookup(MongoCheckpointDatabase.RECORDS, "references", "records"));
		pipeline.add(match(eq("records", List.of())));
		pipeline.add(lookup(MongoCheckpointDatabase.PINS, "body", "pins"));
		pipeline.add(match(eq("pins", List.of())));
		return pipeline;
	}

	private static Document lookup(String collection, String field, String output) {
		return new Document("$lookup", new Document("from", collection).append("localField", "_id")
			.append("foreignField", field).append("pipeline", List.of(new Document("$limit", 1),
					new Document("$project", new Document("_id", 1))))
			.append("as", output));
	}

	private CandidateStats candidateStats() {
		var pipeline = candidates(null);
		pipeline.add(new Document("$group", new Document("_id", null)
			.append("count", new Document("$sum", 1)).append("bytes", new Document("$sum", "$size"))
			.append("oldest", new Document("$min", "$orphanedAt"))));
		pipeline.add(new Document("$project", new Document("count", 1).append("bytes", 1)
			.append("age", new Document("$ifNull", List.of(new Document("$subtract", List.of("$$NOW", "$oldest")), 0)))));
		var stats = database.versions.aggregate(pipeline).first();
		return stats == null ? new CandidateStats(0, 0, 0)
				: new CandidateStats(stats.get("count", Number.class).longValue(), stats.get("bytes", Number.class).longValue(),
						Math.max(0, stats.get("age", Number.class).longValue() / 1000));
	}

	private long sweep(Document key, Duration grace, boolean allowDeletion) {
		return database.transaction(session -> {
			var header = touch(session, key, false);
			if (header == null || referenced(session, key)) {
				return -1L;
			}
			if (header.getDate("orphanedAt") == null) {
				database.versions.updateOne(session, eq("_id", key), Updates.currentDate("orphanedAt"));
				return -1L;
			}
			if (!allowDeletion || database.versions.find(session, and(eq("_id", key), ne("orphanedAt", null),
					MongoCheckpointDatabase.olderThan("orphanedAt", grace))).projection(include("_id")).first() == null) {
				return -1L;
			}
			// Fence the operator's switch as well. Disabling it conflicts with
			// in-flight physical deletion, so a retry sees the new setting.
			var gate = database.collectionModes.findOneAndUpdate(session, and(eq("_id", namespace), eq("enabled", true)),
					Updates.inc("fence", 1L), new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
			if (gate == null) {
				return -1L;
			}
			database.chunks.deleteMany(session, eq("body", key));
			database.versions.deleteOne(session, eq("_id", key));
			return (long) header.getInteger("size");
		});
	}

	private boolean referenced(ClientSession session, Document key) {
		return database.checkpoints.find(session, eq("references", key)).projection(include("_id")).first() != null
				|| database.pins.find(session, eq("body", key)).projection(include("_id")).first() != null;
	}

	private record CandidateStats(long count, long bytes, long oldestSeconds) {
	}

	public record GcResult(boolean deletionEnabled, long candidates, long candidateBytes, long oldestCandidateSeconds,
			long deleted, long deletedBytes) implements Result {
	}

	@Override
	public Disposable scheduleGarbageCollection(Duration interval, Duration grace, int batchSize) {
		if (interval.toMillis() <= 0 || grace.isNegative() || batchSize <= 0) {
			throw new IllegalArgumentException("Invalid MongoDB checkpoint GC schedule");
		}
		return Flux.interval(interval).onBackpressureDrop()
			.concatMap(ignored -> Mono.fromCallable(() -> collectGarbage(grace, batchSize))
				.subscribeOn(Schedulers.boundedElastic()).onErrorResume(ex -> {
					logger.warn("MongoDB checkpoint body collection failed", ex);
					return Mono.empty();
				}))
			.subscribe();
	}

}
