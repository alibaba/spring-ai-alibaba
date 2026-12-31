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

import com.alibaba.cloud.ai.graph.GraphRunnerContext;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver.Tag;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;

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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.PREFIX;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.component;

public record KeyValueCheckpointStorage(Owner saver, CheckpointKeyValueDatabase database,
		KeyValueCheckpointBlobStore blobs) implements CheckpointStorage {

	/** Backend-specific execution fencing and access to previously published history. */
	public interface Owner {

		StateSerializer stateSerializer();

		String threadName(RunnableConfig config);

		Optional<Integer> checkpointsNumRetained(RunnableConfig config);

		void fence(CheckpointKeyValueDatabase.Txn tx, RunnableConfig config);

		LegacyThread legacyThread(CheckpointKeyValueDatabase.Txn tx, String thread);

	}

	public record LegacyThread(String generation, boolean released, List<Checkpoint> checkpoints) {
	}

	private static final String ARCHIVES = PREFIX + "archive:";

	private static final int FILE_ARCHIVE_READ_BATCH_SIZE = 64;

	public static String checkpointKey(String id) {
		return PREFIX + "record:" + component(id);
	}

	private static String stateKey(String id) {
		return PREFIX + "state:" + component(id);
	}

	private static String threadKey(String thread) {
		return PREFIX + "thread:" + component(thread);
	}

	private static String historyKey(String generation) {
		return PREFIX + "history:" + component(generation);
	}

	private static String archiveKey(String generation) {
		return ARCHIVES + component(generation);
	}

	@Override
	public boolean supportsExternalCheckpoints() {
		return blobs != null;
	}

	@Override
	public boolean sharesTransactionWith(CheckpointStorage other) {
		return other instanceof KeyValueCheckpointStorage storage && database.sharesTransactionWith(storage.database);
	}

	@Override
	public ReadLease openReadLease(boolean resume) {
		if (blobs == null) {
			throw new IllegalStateException("checkpoint read leases require a blob store");
		}
		return blobs.openRunLease(resume);
	}

	@Override
	public boolean ownsReadLease(ReadLease lease) {
		return blobs != null && blobs.ownsRunLease(lease);
	}

	private KeyValueCheckpointBlobStore.ReadLease runLease(ReadLease lease) {
		if (lease == null) {
			return null;
		}
		if (!ownsReadLease(lease)) {
			throw new IllegalArgumentException("checkpoint requires an open read lease from the same blob store");
		}
		return (KeyValueCheckpointBlobStore.ReadLease) lease;
	}

	@Override
	public Optional<Checkpoint> readCheckpoint(RunnableConfig config, ReadLease lease) {
		return read(config, config.checkPointId().orElse(null), false, null, 1, false, runLease(lease)).checkpoints()
			.stream()
			.findFirst();
	}

	@Override
	public Optional<Checkpoint> readLatest(RunnableConfig config) {
		return read(config, null, false, null, 1, false, null).checkpoints().stream().findFirst();
	}

	@Override
	public Optional<Checkpoint> readForkSource(RunnableConfig config) {
		return config.checkPointId()
			.flatMap(id -> read(config, id, true, null, 1, false, null).checkpoints().stream().findFirst());
	}

	@Override
	public Collection<Checkpoint> readHistory(RunnableConfig config) {
		return read(config, null, false, null, 0, false, null).checkpoints();
	}

	@Override
	public HistoryPage readHistoryPage(RunnableConfig config, Long beforeSequence, int pageSize) {
		if (pageSize <= 0 || pageSize == Integer.MAX_VALUE) {
			throw new IllegalArgumentException(
					"Checkpoint history page size must be positive and below Integer.MAX_VALUE");
		}
		return read(config, null, false, beforeSequence, pageSize, true, null);
	}

	private HistoryPage read(RunnableConfig config, String id, boolean includeArchived, Long beforeSequence, int limit,
			boolean paged, KeyValueCheckpointBlobStore.ReadLease runLease) {
		long started = System.nanoTime();
		boolean success = false;
		var lease = availableLease(runLease);
		try {
			var response = database.transaction(tx -> {
				var rows = find(tx, saver.threadName(config), id, includeArchived, beforeSequence, limit, paged);
				var checkpoints = new ArrayList<Checkpoint>();
				var refs = new LinkedHashSet<Reference>();
				Long cursor = null;
				long last = 0;
				for (var row : rows) {
					if (paged && checkpoints.size() == limit) {
						cursor = last;
						break;
					}
					checkpoints.add(row.checkpoint());
					last = row.sequence();
					if (blobs != null) {
						refs.addAll(CheckpointBlobs.references(row.checkpoint()));
					}
				}
				pin(tx, refs, lease);
				return new HistoryPage(List.copyOf(checkpoints), cursor);
			});
			response.checkpoints().forEach(cp -> cp.withStorageMetadata(cp.storageRevision(), lease));
			success = true;
			return response;
		}
		finally {
			if (blobs != null) {
				blobs.observe("restore", started, success);
			}
		}
	}

	private record Selected(Checkpoint checkpoint, long sequence) {
	}

	private List<Selected> find(CheckpointKeyValueDatabase.Txn tx, String thread, String id, boolean includeArchived,
			Long beforeSequence, int limit, boolean paged) {
		var head = tx.get(threadKey(thread), ThreadHead.class);
		if (head == null) {
			return readLegacy(tx, thread, id, includeArchived, beforeSequence, limit, paged);
		}
		if (id != null) {
			var metadata = tx.get(checkpointKey(id), Metadata.class);
			if (metadata == null || !thread.equals(metadata.thread())
					|| !includeArchived && (head.released() || !head.generation().equals(metadata.generation()))) {
				return List.of();
			}
			return List.of(new Selected(decode(tx, id, metadata), metadata.sequence()));
		}
		if (head.released()) {
			return List.of();
		}
		var rows = new ArrayList<Selected>();
		var history = history(tx, head.generation());
		for (var entry : history.entries()) {
			if (beforeSequence != null && entry.sequence() >= beforeSequence) {
				continue;
			}
			if (limit > 0 && rows.size() == limit) {
				if (paged) {
					rows.add(new Selected(null, entry.sequence()));
				}
				break;
			}
			rows.add(new Selected(decode(tx, entry.id(), requireMetadata(tx, entry.id())), entry.sequence()));
		}
		return rows;
	}

	private List<Selected> readLegacy(CheckpointKeyValueDatabase.Txn tx, String thread, String id, boolean includeArchived, Long beforeSequence, int limit,
			boolean paged) {
		var legacy = saver.legacyThread(tx, thread);
		if (legacy == null || legacy.released() && !includeArchived) {
			return List.of();
		}
		var rows = new ArrayList<Selected>();
		long sequence = legacy.checkpoints().size();
		for (var checkpoint : legacy.checkpoints()) {
			if ((id == null || id.equals(checkpoint.getId()))
					&& (beforeSequence == null || sequence < beforeSequence)) {
				rows.add(new Selected(checkpoint.withStorageMetadata(0, null), sequence));
				if (id != null || limit > 0 && rows.size() >= limit + (paged ? 1 : 0)) {
					break;
				}
			}
			sequence--;
		}
		return rows;
	}

	private Checkpoint decode(CheckpointKeyValueDatabase.Txn tx, String id, Metadata metadata) {
		var state = tx.get(stateKey(id));
		if (state == null) {
			throw new IllegalStateException("Missing checkpoint state: " + id);
		}
		try {
			return Checkpoint.builder()
				.id(id)
				.nodeId(metadata.node())
				.nextNodeId(metadata.nextNode())
				.stateFromBytes(saver.stateSerializer(), state)
				.build()
				.withStorageMetadata(metadata.revision(), null);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot read managed checkpoint", ex);
		}
		catch (ClassNotFoundException ex) {
			throw new IllegalStateException("Cannot read managed checkpoint", ex);
		}
	}

	private static History history(CheckpointKeyValueDatabase.Txn tx, String generation) {
		var history = tx.get(historyKey(generation), History.class);
		return history == null ? new History(List.of()) : history;
	}

	/** Id of the current latest checkpoint of a thread, or null when none is active. */
	private static String latestId(CheckpointKeyValueDatabase.Txn tx, ThreadHead head) {
		if (head == null || head.released()) {
			return null;
		}
		var entries = history(tx, head.generation()).entries();
		return entries.isEmpty() ? null : entries.get(0).id();
	}

	private static Metadata requireMetadata(CheckpointKeyValueDatabase.Txn tx, String id) {
		var metadata = tx.get(checkpointKey(id), Metadata.class);
		if (metadata == null) {
			throw new IllegalStateException("Missing managed checkpoint: " + id);
		}
		return metadata;
	}

	private KeyValueCheckpointBlobStore.ReadLease availableLease(KeyValueCheckpointBlobStore.ReadLease lease) {
		return lease == null && blobs != null ? blobs.viewLease() : lease;
	}

	private static void pin(CheckpointKeyValueDatabase.Txn tx, Set<Reference> refs,
			KeyValueCheckpointBlobStore.ReadLease lease) {
		if (!refs.isEmpty()) {
			lease.pin(tx, refs);
		}
	}

	@Override
	public RunnableConfig commit(Write write, ReadLease lease) {
		return commit(write, runLease(lease), true);
	}

	public RunnableConfig commitDirect(RunnableConfig config, Checkpoint checkpoint) {
		return commit(new Write(config, checkpoint, Map.of(), 0), null, false, null, false);
	}

	/**
	 * Appends a checkpoint only when the thread's latest checkpoint is still the
	 * expected one. The guard and the append run in the same transaction.
	 */
	public RunnableConfig commitDirectIfLatest(RunnableConfig config, String expectedCheckpointId,
			Checkpoint checkpoint) {
		return commit(new Write(config, checkpoint, Map.of(), 0), null, false, expectedCheckpointId, true);
	}

	private RunnableConfig commit(Write write, KeyValueCheckpointBlobStore.ReadLease runLease, boolean strict) {
		return commit(write, runLease, strict, null, false);
	}

	private RunnableConfig commit(Write write, KeyValueCheckpointBlobStore.ReadLease runLease, boolean strict,
			String expectedCheckpointId, boolean conditional) {
		var prepared = prepare(write);
		var lease = availableLease(runLease);
		long started = System.nanoTime();
		Registered committed = null;
		try {
			committed = database.transaction(tx -> {
				var config = write.config();
				saver.fence(tx, config);
				String thread = saver.threadName(config);
				var head = importThread(tx, thread);
				String replacing = conditional ? null : config.checkPointId().orElse(null);
				var result = publish(tx, prepared, head, replacing, strict, expectedCheckpointId, conditional);
				pin(tx, prepared.refs(), lease);
				saver.checkpointsNumRetained(config).ifPresent(count -> pruneHistory(tx, result.generation(), count));
				return result;
			});
			write.checkpoint().withStorageMetadata(committed.revision(), lease);
			return RunnableConfig.builder(write.config()).checkPointId(write.checkpoint().getId()).build();
		}
		finally {
			if (blobs != null) {
				blobs.observeWrite(started, prepared.state().length, write.encodedBytes(),
						committed == null ? null : committed.stats());
			}
		}
	}

	private byte[] encode(Checkpoint checkpoint) {
		try {
			return checkpoint.stateBytesForStorage(saver.stateSerializer());
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot encode checkpoint", ex);
		}
	}

	private Prepared prepare(Write write) {
		var checkpoint = write.checkpoint();
		var refs = CheckpointBlobs.references(checkpoint);
		if (blobs == null && (!refs.isEmpty() || !write.bodies().isEmpty())) {
			throw new IllegalArgumentException("External checkpoint values require the configured blob store");
		}
		return new Prepared(write, encode(checkpoint), refs,
				GraphRunnerContext.retainedChildCheckpoints(checkpoint.runtimeData()));
	}

	private record Prepared(Write write, byte[] state, Set<Reference> refs, Set<String> children) {
	}

	private record ThreadHead(String generation, long sequence, boolean released) {
	}

	private record Archive(String generation, Long archivedAt) {
	}

	private record Entry(String id, long sequence) {
	}

	private record History(List<Entry> entries) {
	}

	private record Metadata(String thread, String generation, long sequence, long revision, String node,
			String nextNode, Set<Reference> references, Set<String> children, long parents) {

		Metadata withParents(long parents) {
			return new Metadata(thread, generation, sequence, revision, node, nextNode, references, children, parents);
		}

	}

	private record Registered(String generation, long revision, KeyValueCheckpointBlobStore.WriteStats stats) {
	}

	private Registered publish(CheckpointKeyValueDatabase.Txn tx, Prepared prepared, ThreadHead head, String replacing,
			boolean strict) {
		return publish(tx, prepared, head, replacing, strict, null, false);
	}

	private Registered publish(CheckpointKeyValueDatabase.Txn tx, Prepared prepared, ThreadHead head, String replacing,
			boolean strict, String expectedCheckpointId, boolean conditional) {
		var write = prepared.write();
		var checkpoint = write.checkpoint();
		String id = checkpoint.getId();
		String thread = saver.threadName(write.config());
		Metadata previous = null;
		long sequence;
		long revision;
		if (replacing == null) {
			if (conditional) {
				String actualLatest = latestId(tx, head);
				if (!Objects.equals(expectedCheckpointId, actualLatest)) {
					throw new IllegalStateException("checkpoint append rejected: expected latest '" + expectedCheckpointId
							+ "' but current latest is '" + actualLatest + "'");
				}
			}
			// History cursors are scoped to the thread name, not to a generation.
			sequence = head == null ? 1 : head.sequence() + 1;
			String generation = head == null || head.released() ? UUID.randomUUID().toString() : head.generation();
			head = new ThreadHead(generation, sequence, false);
			revision = 0;
			tx.put(threadKey(thread), head);
		}
		else {
			previous = tx.get(checkpointKey(replacing), Metadata.class);
			if (head == null || head.released() || previous == null
					|| !head.generation().equals(previous.generation())) {
				throw new NoSuchElementException("No active checkpoint with ID " + replacing + " for thread " + thread);
			}
			long expected = checkpoint.storageRevision();
			if ((strict || expected >= 0) && expected != previous.revision()) {
				throw new IllegalStateException("checkpoint was changed concurrently or has no revision: " + replacing);
			}
			if (blobs == null && !previous.references().isEmpty()) {
				throw new IllegalStateException("Replacing an external checkpoint requires its blob store");
			}
			if (!id.equals(replacing) && previous.parents() > 0) {
				throw new IllegalStateException("Cannot change the ID of a checkpoint retained by its parent");
			}
			sequence = previous.sequence();
			revision = previous.revision() + 1;
		}
		if ((previous == null || !id.equals(replacing)) && tx.get(checkpointKey(id)) != null) {
			throw new IllegalStateException("checkpoint ID already exists: " + id);
		}

		String generation = head.generation();
		var stats = blobs == null ? null : blobs.ensureVersions(tx, prepared.refs(), write.bodies());
		KeyValueCheckpointBlobStore.adjustReferences(tx, previous == null ? Set.of() : previous.references(),
				prepared.refs());
		adjustChildren(tx, previous == null ? Set.of() : previous.children(), prepared.children());
		var metadata = new Metadata(thread, generation, sequence, revision, checkpoint.getNodeId(),
				checkpoint.getNextNodeId(), prepared.refs(), prepared.children(),
				previous == null ? 0 : previous.parents());
		tx.put(checkpointKey(id), metadata);
		tx.put(stateKey(id), prepared.state());
		updateHistory(tx, generation, new Entry(id, sequence), replacing);
		return new Registered(generation, revision, stats);
	}

	private static void updateHistory(CheckpointKeyValueDatabase.Txn tx, String generation, Entry published,
			String replacing) {
		var entries = new ArrayList<>(history(tx, generation).entries());
		if (replacing == null) {
			entries.add(0, published);
		}
		else if (!published.id().equals(replacing)) {
			int position = entries.indexOf(new Entry(replacing, published.sequence()));
			if (position < 0) {
				throw new IllegalStateException("Missing checkpoint in thread history: " + replacing);
			}
			entries.set(position, published);
			tx.remove(checkpointKey(replacing));
			tx.remove(stateKey(replacing));
		}
		else {
			return;
		}
		tx.put(historyKey(generation), new History(entries));
	}

	private ThreadHead importThread(CheckpointKeyValueDatabase.Txn tx, String thread) {
		var head = tx.get(threadKey(thread), ThreadHead.class);
		if (head != null) {
			return head;
		}
		var legacy = saver.legacyThread(tx, thread);
		if (legacy == null) {
			return null;
		}
		long sequence = legacy.checkpoints().size();
		var entries = new ArrayList<Entry>();
		for (var checkpoint : legacy.checkpoints()) {
			var refs = CheckpointBlobs.references(checkpoint);
			var children = GraphRunnerContext.retainedChildCheckpoints(checkpoint.runtimeData());
			if (!refs.isEmpty() || !children.isEmpty()) {
				throw new IllegalStateException("Legacy history contains references that require a separate migration");
			}
			String id = checkpoint.getId();
			if (tx.get(checkpointKey(id)) != null) {
				throw new IllegalStateException("checkpoint ID already exists: " + id);
			}
			tx.put(checkpointKey(id), new Metadata(thread, legacy.generation(), sequence, 0, checkpoint.getNodeId(),
					checkpoint.getNextNodeId(), Set.of(), Set.of(), 0));
			tx.put(stateKey(id), encode(checkpoint));
			entries.add(new Entry(id, sequence--));
		}
		tx.put(historyKey(legacy.generation()), new History(entries));
		head = new ThreadHead(legacy.generation(), legacy.checkpoints().size(), legacy.released());
		tx.put(threadKey(thread), head);
		if (legacy.released()) {
			tx.put(archiveKey(legacy.generation()), new Archive(legacy.generation(), null));
		}
		return head;
	}

	private static void adjustChildren(CheckpointKeyValueDatabase.Txn tx, Set<String> previous, Set<String> updated) {
		for (String id : previous) {
			if (!updated.contains(id)) {
				adjustChild(tx, id, -1);
			}
		}
		for (String id : updated) {
			if (!previous.contains(id)) {
				adjustChild(tx, id, 1);
			}
		}
	}

	private static void adjustChild(CheckpointKeyValueDatabase.Txn tx, String id, int delta) {
		var child = requireMetadata(tx, id);
		if (child.parents() + delta < 0) {
			throw new IllegalStateException("Invalid child checkpoint retention counter: " + id);
		}
		tx.put(checkpointKey(id), child.withParents(child.parents() + delta));
	}

	private static void pruneHistory(CheckpointKeyValueDatabase.Txn tx, String generation, int retained) {
		var history = history(tx, generation);
		if (history.entries().size() <= retained) {
			return;
		}
		var kept = new ArrayList<Entry>();
		for (var entry : history.entries()) {
			if (kept.size() < retained || requireMetadata(tx, entry.id()).parents() > 0) {
				kept.add(entry);
			}
			else {
				removeCheckpoint(tx, entry.id());
			}
		}
		tx.put(historyKey(generation), new History(kept));
	}

	private static void removeCheckpoint(CheckpointKeyValueDatabase.Txn tx, String id) {
		var metadata = requireMetadata(tx, id);
		KeyValueCheckpointBlobStore.adjustReferences(tx, metadata.references(), Set.of());
		adjustChildren(tx, metadata.children(), Set.of());
		tx.remove(checkpointKey(id));
		tx.remove(stateKey(id));
	}

	@Override
	public void commitFork(List<ForkWrite> writes) {
		var inputs = new ArrayList<ForkInput>();
		var targets = new LinkedHashSet<String>();
		for (var entry : writes) {
			if (!sharesTransactionWith(entry.storage())) {
				throw new IllegalArgumentException("checkpoint forks require a shared transaction scope");
			}
			var storage = (KeyValueCheckpointStorage) entry.storage();
			if (!targets.add(storage.saver.threadName(entry.write().config()))) {
				throw new IllegalArgumentException("checkpoint forks require distinct destination threads");
			}
			inputs.add(new ForkInput(storage, storage.prepare(entry.write()), entry.isolatedChild()));
		}

		long started = System.nanoTime();
		List<Registered> committed = null;
		try {
			committed = database.transaction(tx -> {
				for (var entry : inputs) {
					entry.storage.saver.fence(tx, entry.prepared.write().config());
				}
				var results = new ArrayList<Registered>();
				for (var entry : inputs) {
					var target = entry.storage;
					var config = entry.prepared.write().config();
					String thread = target.saver.threadName(config);
					var head = target.importThread(tx, thread);
					if (entry.isolatedChild && head != null && !head.released()) {
						throw new IllegalStateException("checkpoint fork child thread already exists: " + thread);
					}
					var result = target.publish(tx, entry.prepared, head, null, true);
					if (!entry.isolatedChild) {
						target.saver.checkpointsNumRetained(config)
							.ifPresent(count -> pruneHistory(tx, result.generation(), count));
					}
					results.add(result);
				}
				return results;
			});
		}
		finally {
			for (int i = 0; i < inputs.size(); i++) {
				var entry = inputs.get(i);
				if (entry.storage.blobs != null) {
					entry.storage.blobs.observeWrite(started, entry.prepared.state().length,
							entry.prepared.write().encodedBytes(), committed == null ? null : committed.get(i).stats());
				}
			}
		}
	}

	private record ForkInput(KeyValueCheckpointStorage storage, Prepared prepared, boolean isolatedChild) {
	}

	public Tag release(RunnableConfig config) {
		String thread = saver.threadName(config);
		return database.transaction(tx -> {
			saver.fence(tx, config);
			var head = importThread(tx, thread);
			if (head == null || head.released()) {
				throw new IllegalStateException("No active checkpoint thread: " + thread);
			}
			var rows = history(tx, head.generation()).entries()
				.stream()
				.map(entry -> decode(tx, entry.id(), requireMetadata(tx, entry.id())))
				.toList();
			tx.put(threadKey(thread), new ThreadHead(head.generation(), head.sequence(), true));
			tx.put(archiveKey(head.generation()), new Archive(head.generation(), database.nowMillis()));
			return new Tag(thread, rows);
		});
	}

	@Override
	public int pruneArchivedThreads(Duration retention, int batchSize) {
		if (retention.toMillis() <= 0 || batchSize <= 0) {
			throw new IllegalArgumentException("Archive retention and batch size must be positive");
		}
		long cutoff = database.nowMillis() - retention.toMillis();
		var archives = new ArrayList<Archive>();
		if (database instanceof FileCheckpointDatabase) {
			collectFileArchives(archives, cutoff);
		}
		else {
			for (String key : database.scan(ARCHIVES)) {
				var archive = database.transaction(tx -> tx.get(key, Archive.class));
				if (eligibleArchive(archive, cutoff)) {
					archives.add(archive);
				}
			}
		}
		archives.sort(Comparator.comparing(Archive::archivedAt));
		int removed = 0;
		for (var archive : archives) {
			if (removed == batchSize) {
				break;
			}
			if (database.transaction(tx -> pruneArchive(tx, archive.generation(), cutoff))) {
				removed++;
			}
		}
		return removed;
	}

	private void collectFileArchives(List<Archive> archives, long cutoff) {
		// File transactions load the whole manifest. Bound the number of records
		// read under each directory lock without reloading it for each record.
		var keys = database.scan(ARCHIVES).iterator();
		while (keys.hasNext()) {
			var batch = new ArrayList<String>(FILE_ARCHIVE_READ_BATCH_SIZE);
			while (batch.size() < FILE_ARCHIVE_READ_BATCH_SIZE && keys.hasNext()) {
				batch.add(keys.next());
			}
			var eligible = database.transaction(tx -> batch.stream()
				.map(key -> tx.get(key, Archive.class))
				.filter(archive -> eligibleArchive(archive, cutoff))
				.toList());
			archives.addAll(eligible);
		}
	}

	private static boolean eligibleArchive(Archive archive, long cutoff) {
		return archive != null && archive.archivedAt() != null && archive.archivedAt() <= cutoff;
	}

	private static boolean pruneArchive(CheckpointKeyValueDatabase.Txn tx, String generation, long cutoff) {
		var archive = tx.get(archiveKey(generation), Archive.class);
		if (!eligibleArchive(archive, cutoff)) {
			return false;
		}
		var entries = history(tx, generation).entries();
		if (entries.stream().anyMatch(entry -> requireMetadata(tx, entry.id()).parents() > 0)) {
			return false;
		}
		entries.forEach(entry -> removeCheckpoint(tx, entry.id()));
		tx.remove(historyKey(generation));
		tx.remove(archiveKey(generation));
		return true;
	}

	@Override
	public Optional<GarbageCollector> garbageCollector() {
		return Optional.ofNullable(blobs);
	}

}
