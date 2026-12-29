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

import com.alibaba.cloud.ai.graph.GraphRunnerContext;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver.Tag;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.mongodb.client.ClientSession;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Binary;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoSaver.threadName;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Sorts.descending;

record MongoCheckpointStorage(MongoSaver saver, MongoCheckpointDatabase database, MongoCheckpointBlobStore blobs)
		implements CheckpointStorage {

	@Override
	public boolean supportsExternalCheckpoints() {
		return blobs != null;
	}

	@Override
	public boolean sharesTransactionWith(CheckpointStorage other) {
		return other instanceof MongoCheckpointStorage mongo && database.sharesTransactionWith(mongo.database);
	}

	@Override
	public ReadLease openReadLease(boolean resume) {
		if (blobs == null) {
			throw new IllegalStateException("MongoDB checkpoint read leases require a blob store");
		}
		return blobs.openRunLease(resume);
	}

	@Override
	public boolean ownsReadLease(ReadLease lease) {
		return blobs != null && blobs.ownsRunLease(lease);
	}

	private MongoCheckpointBlobStore.ReadLease runLease(ReadLease lease) {
		if (lease == null) {
			return null;
		}
		if (!ownsReadLease(lease)) {
			throw new IllegalArgumentException("MongoDB checkpoint requires an open read lease from the same blob store");
		}
		return (MongoCheckpointBlobStore.ReadLease) lease;
	}

	@Override
	public Optional<Checkpoint> readCheckpoint(RunnableConfig config, ReadLease lease) {
		return read(config, config.checkPointId().orElse(null), false, null, 1, runLease(lease)).checkpoints()
			.stream().findFirst();
	}

	@Override
	public Optional<Checkpoint> readLatest(RunnableConfig config) {
		return read(config, null, false, null, 1, null).checkpoints().stream().findFirst();
	}

	@Override
	public Optional<Checkpoint> readForkSource(RunnableConfig config) {
		return config.checkPointId().flatMap(id ->
			read(config, id, true, null, 1, null).checkpoints().stream().findFirst());
	}

	@Override
	public Collection<Checkpoint> readHistory(RunnableConfig config) {
		return read(config, null, false, null, 0, null).checkpoints();
	}

	@Override
	public HistoryPage readHistoryPage(RunnableConfig config, Long beforeSequence, int pageSize) {
		if (pageSize <= 0 || pageSize == Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Checkpoint history page size must be positive and below Integer.MAX_VALUE");
		}
		return read(config, null, false, beforeSequence, pageSize, null);
	}

	private HistoryPage read(RunnableConfig config, String id, boolean includeArchived, Long beforeSequence, int pageSize,
			MongoCheckpointBlobStore.ReadLease lease) {
		long started = System.nanoTime();
		boolean success = false;
		try {
			var response = database.transaction(session -> {
				var rows = find(session, threadName(config), id, includeArchived, beforeSequence, pageSize);
				var checkpoints = new ArrayList<Checkpoint>();
				var refs = new LinkedHashSet<Reference>();
				Long cursor = null;
				long last = 0;
				for (var row : rows) {
					if (pageSize > 0 && checkpoints.size() == pageSize) {
						cursor = last;
						break;
					}
					checkpoints.add(row.checkpoint());
					last = row.sequence();
					if (blobs != null) {
						refs.addAll(CheckpointBlobs.references(row.checkpoint()));
					}
				}
				var reader = pin(session, refs, lease);
				return new ReadResult(checkpoints, cursor, reader);
			});
			response.checkpoints().forEach(cp -> cp.withStorageMetadata(cp.storageRevision(), response.reader()));
			success = true;
			return new HistoryPage(List.copyOf(response.checkpoints()), response.cursor());
		}
		finally {
			if (blobs != null) {
				blobs.observe("restore", started, success);
			}
		}
	}

	private record ReadResult(List<Checkpoint> checkpoints, Long cursor, MongoCheckpointBlobStore.ReadLease reader) {
	}

	private record Selected(Checkpoint checkpoint, long sequence) {
	}

	private List<Selected> find(ClientSession session, String thread, String id, boolean includeArchived,
			Long beforeSequence, int pageSize) {
		var head = database.threads.find(session, eq("_id", thread)).first();
		if (head == null) {
			return readLegacy(session, thread, id, includeArchived, beforeSequence, pageSize);
		}

		if (includeArchived) {
			var source = database.checkpoints.find(session, and(eq("thread", thread), eq("checkpointId", id))).first();
			return source == null ? List.of() : List.of(decodeSelected(source));
		}
		if (head.getBoolean("released", false)) {
			return List.of();
		}
		Bson query = eq("generation", head.getString("generation"));
		if (id != null) {
			query = and(query, eq("checkpointId", id));
		}
		if (beforeSequence != null) {
			query = and(query, lt("sequence", beforeSequence));
		}
		var search = database.checkpoints.find(session, query).sort(descending("sequence"));
		if (pageSize > 0) {
			search.limit(pageSize + 1);
		}
		return search.map(this::decodeSelected).into(new ArrayList<>());
	}

	private List<Selected> readLegacy(ClientSession session, String thread, String id, boolean includeArchived,
			Long beforeSequence, int pageSize) {
		var legacy = saver.legacyThread(session, thread);
		if (legacy == null || legacy.released() && !includeArchived) {
			return List.of();
		}
		var rows = new ArrayList<Selected>();
		long sequence = legacy.checkpoints().size();
		for (var checkpoint : legacy.checkpoints()) {
			if ((id == null || id.equals(checkpoint.getId())) && (beforeSequence == null || sequence < beforeSequence)) {
				rows.add(new Selected(checkpoint.withStorageMetadata(0, null), sequence));
				if (pageSize > 0 && rows.size() > pageSize) {
					break;
				}
			}
			sequence--;
		}
		return rows;
	}

	private Selected decodeSelected(Document row) {
		return new Selected(decode(row), row.getLong("sequence"));
	}

	private Checkpoint decode(Document record) {
		try {
			return Checkpoint.builder().id(record.getString("checkpointId"))
				.nodeId(record.getString("node")).nextNodeId(record.getString("nextNode"))
				.stateFromBytes(saver.stateSerializer(), record.get("state", Binary.class).getData())
				.build().withStorageMetadata(record.getLong("revision"), null);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot read managed MongoDB checkpoint", ex);
		}
		catch (ClassNotFoundException ex) {
			throw new IllegalStateException("Cannot read managed MongoDB checkpoint", ex);
		}
	}

	private MongoCheckpointBlobStore.ReadLease pin(ClientSession session, Set<Reference> refs,
			MongoCheckpointBlobStore.ReadLease lease) {
		if (refs.isEmpty()) {
			return lease;
		}
		var requested = lease == null ? blobs.viewLease(session) : lease;
		requested.pin(session, refs);
		return requested;
	}

	@Override
	public RunnableConfig commit(Write write, ReadLease lease) {
		return commit(write, runLease(lease), true, null);
	}

	RunnableConfig commitDirect(RunnableConfig config, Checkpoint checkpoint) {
		return commit(new Write(config, checkpoint, Map.of(), 0), null, false, null);
	}

	RunnableConfig commitDirectIfLatest(RunnableConfig config, MongoSaver.ExpectedLatest expected, Checkpoint checkpoint) {
		return commit(new Write(config, checkpoint, Map.of(), 0), null, false, expected);
	}

	private String latestId(ClientSession session, Document head) {
		if (head == null || head.getBoolean("released", false)) {
			return null;
		}
		var latest = database.checkpoints.find(session, eq("generation", head.getString("generation")))
			.sort(descending("sequence")).projection(include("checkpointId")).first();
		return latest == null ? null : latest.getString("checkpointId");
	}

	private RunnableConfig commit(Write write, MongoCheckpointBlobStore.ReadLease lease, boolean strict,
			MongoSaver.ExpectedLatest expected) {
		long started = System.nanoTime();
		var prepared = prepare(write);
		Committed committed = null;
		try {
			committed = database.transaction(session -> {
				var config = write.config();
				saver.fence(session, config);
				var head = importThread(session, threadName(config));
				// A transaction retry must check the caller's original base again.
				if (expected != null) {
					expected.check(latestId(session, head));
				}
				String replacing = expected == null ? config.checkPointId().orElse(null) : null;
				var result = publish(session, prepared, head, replacing, strict);
				var reader = pin(session, prepared.refs(), lease);
				saver.checkpointsNumRetained(config).ifPresent(count -> pruneHistory(session, result.generation(), count));
				return new Committed(result, reader);
			});
			write.checkpoint().withStorageMetadata(committed.checkpoint().revision(), committed.reader());
			return RunnableConfig.builder(write.config()).checkPointId(write.checkpoint().getId()).build();
		}
		finally {
			if (blobs != null) {
				blobs.observeWrite(started, prepared.state().length, write.encodedBytes(),
						committed == null ? null : committed.checkpoint().stats());
			}
		}
	}

	private Prepared prepare(Write write) {
		var checkpoint = write.checkpoint();
		var refs = CheckpointBlobs.references(checkpoint);
		if (blobs == null && (!refs.isEmpty() || !write.bodies().isEmpty())) {
			throw new IllegalArgumentException("External MongoDB checkpoint values require the configured blob store");
		}
		return new Prepared(write, encode(checkpoint), refs, GraphRunnerContext.retainedChildCheckpoints(checkpoint.runtimeData()));
	}

	private byte[] encode(Checkpoint checkpoint) {
		try {
			return checkpoint.stateBytesForStorage(saver.stateSerializer());
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot encode MongoDB checkpoint", ex);
		}
	}

	private record Prepared(Write write, byte[] state, Set<Reference> refs, Set<String> children) {
	}

	private record Committed(Registered checkpoint, MongoCheckpointBlobStore.ReadLease reader) {
	}

	private record Registered(String generation, long revision, MongoCheckpointBlobStore.WriteStats stats) {
	}

	private Registered publish(ClientSession session, Prepared prepared, Document head, String replacing, boolean strict) {
		var write = prepared.write();
		var checkpoint = write.checkpoint();
		String thread = threadName(write.config());
		Document previous = null;
		long sequence;
		long revision;
		String generation;
		if (replacing == null) {
			head = appendToThread(session, thread, head);
			generation = head.getString("generation");
			sequence = head.getLong("sequence");
			revision = 0L;
		}
		else {
			if (head == null || head.getBoolean("released", false)) {
				throw new NoSuchElementException("No active MongoDB checkpoint thread: " + thread);
			}
			generation = head.getString("generation");
			previous = database.checkpoints.find(session, and(eq("generation", generation), eq("checkpointId", replacing)))
				.first();
			if (previous == null) {
				throw new NoSuchElementException("MongoDB checkpoint is missing: " + replacing);
			}
			long expected = checkpoint.storageRevision();
			long current = previous.getLong("revision");
			if ((strict || expected >= 0) && expected != current) {
				throw new IllegalStateException("MongoDB checkpoint was changed concurrently or has no revision: " + replacing);
			}
			if (blobs == null && !previous.getList("references", Document.class, List.of()).isEmpty()) {
				throw new IllegalStateException("Replacing an external MongoDB checkpoint requires its blob store");
			}
			if (!replacing.equals(checkpoint.getId()) && retainedByParent(session, List.of(replacing))) {
				throw new IllegalStateException("Cannot change the ID of a MongoDB checkpoint retained by its parent");
			}
			sequence = previous.getLong("sequence");
			revision = current + 1;
		}

		var stats = blobs == null ? null : blobs.ensureVersions(session, prepared.refs(), write.bodies());
		retainChildren(session, prepared.children());
		var row = record(thread, generation, sequence, revision, prepared);
		if (previous == null) {
			database.checkpoints.insertOne(session, row);
		}
		else {
			row.put("_id", previous.get("_id"));
			database.checkpoints.replaceOne(session, eq("_id", row.get("_id")), row);
		}
		return new Registered(generation, revision, stats);
	}

	private static Document record(String thread, String generation, long sequence, long revision, Prepared prepared) {
		var checkpoint = prepared.write().checkpoint();
		return new Document("checkpointId", checkpoint.getId()).append("thread", thread).append("generation", generation)
			.append("sequence", sequence).append("revision", revision).append("node", checkpoint.getNodeId())
			.append("nextNode", checkpoint.getNextNodeId()).append("state", new Binary(prepared.state()))
			.append("references", prepared.refs().stream().sorted().map(MongoCheckpointBlobStore::key).toList())
			.append("childIds", prepared.children().stream().sorted().toList());
	}

	private Document appendToThread(ClientSession session, String thread, Document head) {
		if (head == null || head.getBoolean("released", false)) {
			var record = new Document("_id", thread).append("generation", UUID.randomUUID().toString())
				.append("sequence", 1L).append("released", false);
			if (head == null) {
				database.threads.insertOne(session, record);
			}
			else {
				database.threads.replaceOne(session, eq("_id", thread), record);
			}
			return record;
		}
		return database.threads.findOneAndUpdate(session, eq("_id", thread), Updates.inc("sequence", 1L),
				new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
	}

	private Document importThread(ClientSession session, String thread) {
		var head = database.threads.find(session, eq("_id", thread)).first();
		if (head != null) {
			return head;
		}
		var legacy = saver.legacyThread(session, thread);
		if (legacy == null) {
			return null;
		}
		long sequence = legacy.checkpoints().size();
		var rows = new ArrayList<Document>();
		for (var checkpoint : legacy.checkpoints()) {
			var refs = CheckpointBlobs.references(checkpoint);
			var children = GraphRunnerContext.retainedChildCheckpoints(checkpoint.runtimeData());
			if (!refs.isEmpty() || !children.isEmpty()) {
				throw new IllegalStateException("Legacy MongoDB history contains references that require a separate migration");
			}
			var prepared = new Prepared(new Write(RunnableConfig.builder().threadId(thread).build(), checkpoint, Map.of(), 0),
					encode(checkpoint), refs, children);
			rows.add(record(thread, legacy.generation(), sequence--, 0, prepared));
		}
		if (!rows.isEmpty()) {
			database.checkpoints.insertMany(session, rows);
		}
		head = new Document("_id", thread).append("generation", legacy.generation())
			.append("sequence", (long) legacy.checkpoints().size()).append("released", legacy.released());
		database.threads.insertOne(session, head);
		if (legacy.released()) {
			// The old saver did not record archive time. Never age these out automatically.
			database.archives.insertOne(session, new Document("_id", legacy.generation()).append("thread", thread));
		}
		return head;
	}

	private void retainChildren(ClientSession session, Set<String> childIds) {
		for (String id : childIds.stream().sorted().toList()) {
			// Conflict with deletion of an exact child even when both transactions
			// selected their respective snapshots before the other committed.
			if (database.checkpoints.updateOne(session, eq("checkpointId", id), Updates.inc("childFence", 1L))
				.getMatchedCount() == 0) {
				throw new IllegalStateException("The child MongoDB checkpoint is no longer retained: " + id);
			}
		}
	}

	private boolean retainedByParent(ClientSession session, List<String> childIds) {
		return !childIds.isEmpty() && database.checkpoints.find(session, in("childIds", childIds))
			.projection(include("_id")).first() != null;
	}

	private void pruneHistory(ClientSession session, String generation, int retained) {
		var stale = database.checkpoints.find(session, eq("generation", generation)).sort(descending("sequence"))
			.skip(retained).projection(include("_id", "checkpointId"));
		for (var row : stale) {
			if (!retainedByParent(session, List.of(row.getString("checkpointId")))) {
				database.checkpoints.deleteOne(session, eq("_id", row.get("_id")));
			}
		}
	}

	@Override
	public void commitFork(List<ForkWrite> writes) {
		var input = new ArrayList<ForkInput>();
		var targets = new LinkedHashSet<String>();
		for (var entry : writes) {
			if (!sharesTransactionWith(entry.storage())) {
				throw new IllegalArgumentException("MongoDB checkpoint forks require the same MongoClient and database for all savers");
			}
			if (!targets.add(threadName(entry.write().config()))) {
				throw new IllegalArgumentException("MongoDB checkpoint forks require distinct destination threads");
			}
			var storage = (MongoCheckpointStorage) entry.storage();
			input.add(new ForkInput(storage, storage.prepare(entry.write()), entry.isolatedChild()));
		}

		long started = System.nanoTime();
		List<Registered> committed = null;
		try {
			committed = database.transaction(session -> {
				var ordered = input.stream().sorted(Comparator.comparing(entry ->
						threadName(entry.prepared().write().config()))).toList();
				for (var entry : ordered) {
					entry.storage.saver.fence(session, entry.prepared().write().config());
				}
				var results = new ArrayList<Registered>();
				for (var entry : input) {
					var target = entry.storage;
					var config = entry.prepared.write().config();
					var thread = threadName(config);
					var head = target.importThread(session, thread);
					if (entry.isolatedChild && head != null && !head.getBoolean("released", false)) {
						throw new IllegalStateException("MongoDB checkpoint fork child thread already exists: " + thread);
					}
					var result = target.publish(session, entry.prepared, head, null, true);
					if (!entry.isolatedChild) {
						target.saver.checkpointsNumRetained(config)
							.ifPresent(count -> target.pruneHistory(session, result.generation(), count));
					}
					results.add(result);
				}
				return results;
			});
		}
		finally {
			for (int i = 0; i < input.size(); i++) {
				var entry = input.get(i);
				if (entry.storage.blobs != null) {
					entry.storage.blobs.observeWrite(started, entry.prepared.state().length,
							entry.prepared.write().encodedBytes(), committed == null ? null : committed.get(i).stats());
				}
			}
		}
	}

	private record ForkInput(MongoCheckpointStorage storage, Prepared prepared, boolean isolatedChild) {
	}

	Tag release(RunnableConfig config) {
		String thread = threadName(config);
		return database.transaction(session -> {
			saver.fence(session, config);
			var head = importThread(session, thread);
			if (head == null || head.getBoolean("released", false)) {
				throw new IllegalStateException("No active MongoDB checkpoint thread: " + thread);
			}
			String generation = head.getString("generation");
			var checkpoints = database.checkpoints.find(session, eq("generation", generation)).sort(descending("sequence"))
				.map(this::decode).into(new ArrayList<>());
			database.threads.updateOne(session, eq("_id", thread), Updates.set("released", true));
			database.archives.updateOne(session, eq("_id", generation),
					Updates.combine(Updates.set("thread", thread), Updates.currentDate("archivedAt")),
					new UpdateOptions().upsert(true));
			return new Tag(thread, List.copyOf(checkpoints));
		});
	}

	@Override
	public int pruneArchivedThreads(Duration retention, int batchSize) {
		if (retention.toMillis() <= 0 || batchSize <= 0) {
			throw new IllegalArgumentException("Archive retention and batch size must be positive");
		}
		var expired = and(ne("archivedAt", null), MongoCheckpointDatabase.olderThan("archivedAt", retention));
		int removed = 0;
		try (var cursor = database.archives.find(expired).sort(ascending("archivedAt")).projection(include("_id")).iterator()) {
			while (removed < batchSize && cursor.hasNext()) {
				String id = cursor.next().getString("_id");
				if (database.transaction(session -> pruneArchive(session, id, expired))) {
					removed++;
				}
			}
		}
		return removed;
	}

	private boolean pruneArchive(ClientSession session, String id, Bson expired) {
		if (database.archives.find(session, and(eq("_id", id), expired)).projection(include("_id")).first() == null) {
			return false;
		}
		var generation = eq("generation", id);
		var childIds = database.checkpoints.find(session, generation).projection(include("checkpointId"))
			.map(row -> row.getString("checkpointId")).into(new ArrayList<>());
		if (retainedByParent(session, childIds)) {
			return false;
		}
		database.checkpoints.deleteMany(session, generation);
		return database.archives.deleteOne(session, eq("_id", id)).getDeletedCount() == 1;
	}

	@Override
	public Optional<GarbageCollector> garbageCollector() {
		return Optional.ofNullable(blobs);
	}

}
