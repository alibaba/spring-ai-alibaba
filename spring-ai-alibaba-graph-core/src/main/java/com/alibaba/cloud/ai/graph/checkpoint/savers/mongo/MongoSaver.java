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

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointCutover;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.alibaba.cloud.ai.graph.serializer.check_point.CheckPointSerializer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import com.mongodb.BasicDBObject;
import com.mongodb.ClientSessionOptions;
import com.mongodb.MongoDriverInformation;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.UpdateOptions;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.lang.String.format;

public class MongoSaver implements ManagedCheckpointSaver {

	private static final Logger logger = LoggerFactory.getLogger(MongoSaver.class);

	private static final MongoDriverInformation DRIVER_INFO = MongoDriverInformation.builder()
			.driverName("spring-ai-alibaba")
			.build();
	static final String DB_NAME = "check_point_db";
	private static final String THREAD_META_COLLECTION = "thread_meta";
	private static final String CHECKPOINT_COLLECTION = "checkpoint_collection";
	private static final String BRIDGE_MODE_COLLECTION = "checkpoint_write_format";
	private static final String BRIDGE_MODE_ID = "checkpoint-v1";
	private static final String EXECUTION_LEASE_COLLECTION = "execution_lease";
	private static final String THREAD_META_PREFIX = "mongo:thread:meta:";
	private static final String CHECKPOINT_PREFIX = "mongo:checkpoint:content:";
	private static final String DOCUMENT_CONTENT_KEY = "checkpoint_content";
	// Thread meta document field names
	private static final String FIELD_THREAD_ID = "thread_id";
	private static final String FIELD_IS_RELEASED = "is_released";
	private static final String FIELD_THREAD_NAME = "thread_name";
	private final CheckPointSerializer checkpointSerializer;
	private final MongoClient client;
	private final MongoDatabase database;
	private final TransactionOptions txnOptions;
	private final StateSerializer stateSerializer;
	private final MongoCheckpointDatabase managedDatabase;
	private final MongoCheckpointStorage managedStorage;
	private final String legacySnapshot;

	/**
	 * Protected constructor for MongoSaver.
	 * Use {@link #builder()} to create instances.
	 *
	 * @param client the client
	 * @param stateSerializer the state serializer
	 */
	protected MongoSaver(MongoClient client, StateSerializer stateSerializer) {
		this(client, stateSerializer, DB_NAME, false);
	}

	private MongoSaver(MongoClient client, StateSerializer stateSerializer, String databaseName, Boolean requested) {
		Objects.requireNonNull(client, "client cannot be null");
		Objects.requireNonNull(stateSerializer, "stateSerializer cannot be null");
		this.client = client;
		try {
			Method appendMetadata = client.getClass().getMethod("appendMetadata", MongoDriverInformation.class);
			appendMetadata.invoke(client, DRIVER_INFO);
		}
		catch (Exception ignored) {
			// appendMetadata not available in this driver version — skip silently
		}
		this.database = client.getDatabase(databaseName);
		this.txnOptions = TransactionOptions.builder().writeConcern(WriteConcern.MAJORITY).build();
		this.checkpointSerializer = new CheckPointSerializer(stateSerializer);
		this.stateSerializer = stateSerializer;
		boolean useCompatibility = Boolean.FALSE.equals(requested);
		String mode = useCompatibility ? null : readBridgeMode();
		String snapshot = CheckpointCutover.snapshot(mode);
		boolean supported = !useCompatibility
				&& (Boolean.TRUE.equals(requested) || snapshot != null || supportsManagedStorage());
		if (mode == null && supported) {
			if (!hasNoLegacyStorage()) {
				rememberCompatibility();
				snapshot = CheckpointCutover.snapshot(readBridgeMode());
			}
			else {
				new MongoCheckpointDatabase(client, databaseName).initialize();
				snapshot = freezeAndPublish();
			}
		}
		this.legacySnapshot = snapshot;
		this.managedDatabase = snapshot == null ? null : new MongoCheckpointDatabase(client, databaseName);
		this.managedStorage = snapshot == null ? null : new MongoCheckpointStorage(this, managedDatabase, null);
		Runtime.getRuntime().addShutdownHook(new Thread(client::close));
	}

	/**
	 * Creates a new builder for MongoSaver.
	 * @return a new Builder instance
	 */
	public static Builder builder() {
		return new Builder();
	}

	@Override
	public ExecutionLease acquireExecutionLease(RunnableConfig config) {
		if (managedStorage == null) {
			requireCurrentCompatibilityMode();
		}
		return new MongoExecutionLease(this, database.getCollection(EXECUTION_LEASE_COLLECTION),
				config.threadId().orElse(THREAD_ID_DEFAULT));
	}

	private MongoExecutionLease lease(RunnableConfig config) {
		return config.metadata(MongoExecutionLease.CONFIG_KEY).filter(MongoExecutionLease.class::isInstance)
				.map(MongoExecutionLease.class::cast)
				.filter(lease -> lease.belongsTo(this, config.threadId().orElse(THREAD_ID_DEFAULT))).orElse(null);
	}

	private String serializeCheckpoints(List<Checkpoint> checkpoints) throws IOException {
		try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
			 ObjectOutputStream oos = new ObjectOutputStream(baos)) {
			oos.writeInt(checkpoints.size());
			for (Checkpoint checkpoint : checkpoints) {
				checkpointSerializer.writeBare(checkpoint, oos);
			}
			oos.flush();
			byte[] bytes = baos.toByteArray();
			return Base64.getEncoder().encodeToString(bytes);
		}
	}

	private LinkedList<Checkpoint> deserializeCheckpoints(String content) throws IOException, ClassNotFoundException {
		if (content == null || content.isEmpty()) {
			return new LinkedList<>();
		}
		byte[] bytes = Base64.getDecoder().decode(content);
		try (ByteArrayInputStream bais = new ByteArrayInputStream(bytes);
			 ObjectInputStream ois = new ObjectInputStream(bais)) {
			int size = ois.readInt();
			LinkedList<Checkpoint> checkpoints = new LinkedList<>();
			for (int i = 0; i < size; i++) {
				checkpoints.add(checkpointSerializer.read(ois));
			}
			return checkpoints;
		}
	}

	/**
	 * Gets or creates a thread_id for the given thread_name.
	 * If an active thread exists, returns its thread_id.
	 * If no active thread exists or the thread is released, creates a new thread_id.
	 *
	 * This method uses atomic operations to prevent race conditions in concurrent scenarios.
	 * Uses findOneAndUpdate with conditional logic to ensure thread-safe creation.
	 *
	 * @param threadName the thread name
	 * @param clientSession the MongoDB client session for transaction
	 * @return the thread_id (UUID string)
	 */
	private String getOrCreateThreadId(String threadName, ClientSession clientSession, ExpectedLatest expected) {
		MongoCollection<Document> threadMetaCollection = database.getCollection(THREAD_META_COLLECTION);
		String metaId = THREAD_META_PREFIX + threadName;

		// Step 1: Try to atomically get an active thread
		// Filter: _id matches AND is_released != true
		Document activeThreadFilter = new Document("_id", metaId)
				.append(FIELD_IS_RELEASED, new Document("$ne", true));

		FindOneAndUpdateOptions findOptions = new FindOneAndUpdateOptions()
				.returnDocument(ReturnDocument.AFTER);

		// release() updates this document, not the history. Force a real write for
		// conditional appends even when two accesses fall in the same millisecond.
		Document existingDoc = threadMetaCollection.findOneAndUpdate(
				clientSession,
				activeThreadFilter,
				expected == null ? Updates.currentDate("_lastAccessed") : Updates.inc("_conditionalWrites", 1L),
				findOptions
		);

		if (existingDoc != null) {
			String threadId = existingDoc.getString(FIELD_THREAD_ID);
			if (threadId != null) {
				// Active thread exists, return its thread_id
				return threadId;
			}
		}

		if (expected != null) {
			expected.check(null);
		}

		// Step 2: No active thread exists, create a new one atomically
		// Strategy: Use findOneAndUpdate with upsert, but handle two cases:
		// a) Document doesn't exist - upsert will create it
		// b) Document exists but is_released == true - update it conditionally

		String newThreadId = UUID.randomUUID().toString();
		FindOneAndUpdateOptions upsertOptions = new FindOneAndUpdateOptions()
				.upsert(true)
				.returnDocument(ReturnDocument.AFTER);

		// First, try to create if document doesn't exist (using upsert)
		// This will create the document if it doesn't exist
		Document createResult = threadMetaCollection.findOneAndUpdate(
				clientSession,
				Filters.eq("_id", metaId), // This matches if exists, or creates if not (with upsert)
				Updates.combine(
						// Only set these when inserting (document doesn't exist)
						Updates.setOnInsert(FIELD_THREAD_ID, newThreadId),
						Updates.setOnInsert(FIELD_IS_RELEASED, false)
				),
				upsertOptions
		);

		if (createResult != null) {
			Boolean isReleased = createResult.getBoolean(FIELD_IS_RELEASED, false);
			String existingThreadId = createResult.getString(FIELD_THREAD_ID);

			// If document was just created or was already active, return the thread_id
			if (existingThreadId != null && !Boolean.TRUE.equals(isReleased)) {
				return existingThreadId;
			}

			// If document exists but is released, update it atomically
			// Use conditional update to ensure we only update if still released
			if (Boolean.TRUE.equals(isReleased)) {
				Document updateResult = threadMetaCollection.findOneAndUpdate(
						clientSession,
						Filters.and(
								Filters.eq("_id", metaId),
								Filters.eq(FIELD_IS_RELEASED, true) // Only update if still released
						),
						Updates.combine(
								Updates.set(FIELD_THREAD_ID, newThreadId),
								Updates.set(FIELD_IS_RELEASED, false)
						),
						new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
				);

				if (updateResult != null) {
					return updateResult.getString(FIELD_THREAD_ID);
				}

				// If update failed (another thread already updated it), query again
				Document finalDoc = threadMetaCollection.find(clientSession, new BasicDBObject("_id", metaId)).first();
				if (finalDoc != null) {
					String finalThreadId = finalDoc.getString(FIELD_THREAD_ID);
					Boolean finalIsReleased = finalDoc.getBoolean(FIELD_IS_RELEASED, false);
					if (finalThreadId != null && !Boolean.TRUE.equals(finalIsReleased)) {
						return finalThreadId;
					}
				}
			}
		}

		// Final fallback: query again to get the current state
		Document finalDoc = threadMetaCollection.find(clientSession, new BasicDBObject("_id", metaId)).first();
		if (finalDoc != null) {
			String finalThreadId = finalDoc.getString(FIELD_THREAD_ID);
			if (finalThreadId != null) {
				return finalThreadId;
			}
		}

		return newThreadId;
	}

	/**
	 * Gets the active thread_id for the given thread_name.
	 * Returns null if no active thread exists.
	 *
	 * @param threadName the thread name
	 * @param clientSession the MongoDB client session for transaction
	 * @return the active thread_id, or null if not found
	 */
	private String getActiveThreadId(String threadName, ClientSession clientSession) {
		MongoCollection<Document> threadMetaCollection = database.getCollection(THREAD_META_COLLECTION);
		String metaId = THREAD_META_PREFIX + threadName;

		Document metaDoc = threadMetaCollection.find(clientSession, new BasicDBObject("_id", metaId)).first();

		if (metaDoc != null) {
			String threadId = metaDoc.getString(FIELD_THREAD_ID);
			Boolean isReleased = metaDoc.getBoolean(FIELD_IS_RELEASED, false);

			if (threadId != null && !Boolean.TRUE.equals(isReleased)) {
				return threadId;
			}
		}

		return null; // No active thread exists
	}

	@Override
	public Collection<Checkpoint> list(RunnableConfig config) {
		if (managedStorage != null) {
			return managedStorage.readHistory(config);
		}
		requireCurrentCompatibilityMode();
		Optional<String> threadNameOpt = config.threadId();
		if (!threadNameOpt.isPresent()) {
			throw new IllegalArgumentException("threadId is not allowed to be null");
		}

		String threadName = threadNameOpt.get();
		ClientSession clientSession = this.client
				.startSession(ClientSessionOptions.builder().defaultTransactionOptions(txnOptions).build());
		clientSession.startTransaction();
		List<Checkpoint> checkpoints = null;
		try {
			// Get active thread_id for the thread_name
			String threadId = getActiveThreadId(threadName, clientSession);
			if (threadId == null) {
				clientSession.commitTransaction();
				return Collections.emptyList();
			}

			// Use thread_id to query checkpoints
			MongoCollection<Document> collection = database.getCollection(CHECKPOINT_COLLECTION);
			String checkpointId = CHECKPOINT_PREFIX + threadId;
			Document document = collection.find(clientSession, new BasicDBObject("_id", checkpointId)).first();
			if (document == null) {
				clientSession.commitTransaction();
				return Collections.emptyList();
			}
			String checkpointsStr = document.getString(DOCUMENT_CONTENT_KEY);
			checkpoints = deserializeCheckpoints(checkpointsStr);
			clientSession.commitTransaction();
		}
		catch (Exception e) {
			clientSession.abortTransaction();
			throw new RuntimeException(e);
		}
		finally {
			clientSession.close();
		}
		return checkpoints;
	}

	@Override
	public Optional<Checkpoint> get(RunnableConfig config) {
		if (managedStorage != null) {
			return managedStorage.readCheckpoint(config, null);
		}
		requireCurrentCompatibilityMode();
		Optional<String> threadNameOpt = config.threadId();
		if (!threadNameOpt.isPresent()) {
			throw new IllegalArgumentException("threadId is not allow null");
		}

		String threadName = threadNameOpt.get();
		ClientSession clientSession = this.client
				.startSession(ClientSessionOptions.builder().defaultTransactionOptions(txnOptions).build());
		LinkedList<Checkpoint> checkpoints = null;
		try {
			clientSession.startTransaction();

			// Get active thread_id for the thread_name
			String threadId = getActiveThreadId(threadName, clientSession);
			if (threadId == null) {
				clientSession.commitTransaction();
				return Optional.empty();
			}

			// Use thread_id to query checkpoints
			MongoCollection<Document> collection = database.getCollection(CHECKPOINT_COLLECTION);
			String checkpointId = CHECKPOINT_PREFIX + threadId;
			Document document = collection.find(clientSession, new BasicDBObject("_id", checkpointId)).first();
			if (document == null) {
				clientSession.commitTransaction();
				return Optional.empty();
			}
			String checkpointsStr = document.getString(DOCUMENT_CONTENT_KEY);
			checkpoints = deserializeCheckpoints(checkpointsStr);
			clientSession.commitTransaction();

			if (config.checkPointId().isPresent()) {
				List<Checkpoint> finalCheckpoints = checkpoints;
				return config.checkPointId()
						.flatMap(id -> finalCheckpoints.stream()
								.filter(checkpoint -> checkpoint.getId().equals(id))
								.findFirst());
			}
			return getLast(checkpoints, config);
		}
		catch (Exception e) {
			clientSession.abortTransaction();
			throw new RuntimeException(e);
		}
		finally {
			clientSession.close();
		}
	}

	// A null id requires an empty history. A missing guard means plain put.
	record ExpectedLatest(String id) {

		void check(String actual) {
			if (!Objects.equals(id, actual)) {
				throw new IllegalStateException("checkpoint append rejected: expected latest '" + id
						+ "' but current latest is '" + actual + "'");
			}
		}
	}

	@Override
	public RunnableConfig putIfLatest(RunnableConfig config, String expectedCheckpointId, Checkpoint checkpoint) {
		var expected = new ExpectedLatest(expectedCheckpointId);
		if (managedStorage != null) {
			return managedStorage.commitDirectIfLatest(config, expected, checkpoint);
		}
		requireCurrentCompatibilityMode();
		try (var session = client.startSession()) {
			return session.withTransaction(() -> {
				fence(session, config);
				String threadId = getOrCreateThreadId(threadName(config), session, expected);
				String key = CHECKPOINT_PREFIX + threadId;
				var collection = database.getCollection(CHECKPOINT_COLLECTION);
				var document = collection.find(session, Filters.eq("_id", key)).first();
				try {
					var history = document == null ? new LinkedList<Checkpoint>()
							: deserializeCheckpoints(document.getString(DOCUMENT_CONTENT_KEY));
					expected.check(history.isEmpty() ? null : history.getFirst().getId());
					if (history.stream().anyMatch(item -> item.getId().equals(checkpoint.getId()))) {
						throw new IllegalStateException("checkpoint ID already exists: " + checkpoint.getId());
					}
					history.push(checkpoint);
					retainLatestCheckpoints(history, config);
					collection.replaceOne(session, Filters.eq("_id", key),
							new Document("_id", key).append(DOCUMENT_CONTENT_KEY, serializeCheckpoints(history)),
							new ReplaceOptions().upsert(true));
				}
				catch (IOException | ClassNotFoundException ex) {
					throw new IllegalStateException("Cannot read or write MongoDB checkpoint history", ex);
				}
				return RunnableConfig.builder(config).checkPointId(checkpoint.getId()).build();
			}, txnOptions);
		}
	}

	@Override
	public RunnableConfig put(RunnableConfig config, Checkpoint checkpoint) throws Exception {
		if (managedStorage != null) {
			return managedStorage.commitDirect(config, checkpoint);
		}
		requireCurrentCompatibilityMode();
		var lease = lease(config);
		if (lease == null) {
			return putCheckpoint(config, checkpoint, null);
		}
		synchronized (lease) {
			return putCheckpoint(config, checkpoint, lease);
		}
	}

	private RunnableConfig putCheckpoint(RunnableConfig config, Checkpoint checkpoint, MongoExecutionLease lease)
			throws Exception {
		Optional<String> threadNameOpt = config.threadId();
		if (!threadNameOpt.isPresent()) {
			throw new IllegalArgumentException("threadId is not allow null");
		}

		String threadName = threadNameOpt.get();
		ClientSession clientSession = this.client
				.startSession(ClientSessionOptions.builder().defaultTransactionOptions(txnOptions).build());
		clientSession.startTransaction();
		try {
			if (lease != null) {
				lease.fence(clientSession);
			}
			// Get or create thread_id
			String threadId = getOrCreateThreadId(threadName, clientSession, null);

			// Use thread_id as key for checkpoint storage
			MongoCollection<Document> collection = database.getCollection(CHECKPOINT_COLLECTION);
			String checkpointDocId = CHECKPOINT_PREFIX + threadId;
			Document document = collection.find(clientSession, new BasicDBObject("_id", checkpointDocId)).first();
			LinkedList<Checkpoint> checkpointLinkedList = null;

			if (Objects.nonNull(document)) {
				String checkpointsStr = document.getString(DOCUMENT_CONTENT_KEY);
				checkpointLinkedList = deserializeCheckpoints(checkpointsStr);
				LinkedList<Checkpoint> finalCheckpointLinkedList = checkpointLinkedList;
				if (config.checkPointId().isPresent()) { // Replace Checkpoint
					String checkPointId = config.checkPointId().get();
					int index = IntStream.range(0, checkpointLinkedList.size())
							.filter(i -> finalCheckpointLinkedList.get(i).getId().equals(checkPointId))
							.findFirst()
							.orElseThrow(() -> (new NoSuchElementException(
									format("Checkpoint with id %s not found!", checkPointId))));
					finalCheckpointLinkedList.set(index, checkpoint);
					retainLatestCheckpoints(finalCheckpointLinkedList, config);
					Document tempDocument = new Document().append("_id", checkpointDocId)
							.append(DOCUMENT_CONTENT_KEY, serializeCheckpoints(finalCheckpointLinkedList));
					collection.replaceOne(clientSession, Filters.eq("_id", checkpointDocId), tempDocument);
					clientSession.commitTransaction();
					return RunnableConfig.builder(config).checkPointId(checkpoint.getId()).build();
				}
			}

			if (checkpointLinkedList == null) {
				checkpointLinkedList = new LinkedList<>();
				checkpointLinkedList.push(checkpoint); // Add Checkpoint
				retainLatestCheckpoints(checkpointLinkedList, config);
				Document tempDocument = new Document().append("_id", checkpointDocId)
						.append(DOCUMENT_CONTENT_KEY, serializeCheckpoints(checkpointLinkedList));
				collection.insertOne(clientSession, tempDocument);
			}
			else {
				checkpointLinkedList.push(checkpoint); // Add Checkpoint
				retainLatestCheckpoints(checkpointLinkedList, config);
				Document tempDocument = new Document().append("_id", checkpointDocId)
						.append(DOCUMENT_CONTENT_KEY, serializeCheckpoints(checkpointLinkedList));
				ReplaceOptions opts = new ReplaceOptions().upsert(true);
				collection.replaceOne(clientSession, Filters.eq("_id", checkpointDocId), tempDocument, opts);
			}
			clientSession.commitTransaction();
		}
		catch (Exception e) {
			clientSession.abortTransaction();
			throw new RuntimeException(e);
		}
		finally {
			clientSession.close();
		}
		return RunnableConfig.builder(config).checkPointId(checkpoint.getId()).build();
	}

	@Override
	public Tag release(RunnableConfig config) throws Exception {
		if (managedStorage != null) {
			return managedStorage.release(config);
		}
		requireCurrentCompatibilityMode();
		var lease = lease(config);
		if (lease == null) {
			return releaseThread(config, null);
		}
		synchronized (lease) {
			return releaseThread(config, lease);
		}
	}

	private Tag releaseThread(RunnableConfig config, MongoExecutionLease lease) {
		Optional<String> threadNameOpt = config.threadId();
		if (!threadNameOpt.isPresent()) {
			throw new IllegalArgumentException("threadId is not allow null");
		}

		String threadName = threadNameOpt.get();
		ClientSession clientSession = this.client
				.startSession(ClientSessionOptions.builder().defaultTransactionOptions(txnOptions).build());
		clientSession.startTransaction();
		try {
			if (lease != null) {
				lease.fence(clientSession);
			}
			MongoCollection<Document> threadMetaCollection = database.getCollection(THREAD_META_COLLECTION);
			String metaId = THREAD_META_PREFIX + threadName;

			Document metaDoc = threadMetaCollection.find(clientSession, new BasicDBObject("_id", metaId)).first();
			if (metaDoc == null) {
				clientSession.abortTransaction();
				throw new IllegalStateException("Thread not found: " + threadName);
			}

			String threadId = metaDoc.getString(FIELD_THREAD_ID);
			if (threadId == null) {
				clientSession.abortTransaction();
				throw new IllegalStateException("Thread not found: " + threadName);
			}

			// Mark thread as released atomically
			// Use findOneAndUpdate with condition to ensure we only release active threads
			Document releaseFilter = new Document("_id", metaId)
					.append(FIELD_IS_RELEASED, false); // Only release if not already released

			Document updatedDoc = threadMetaCollection.findOneAndUpdate(
					clientSession,
					releaseFilter,
					Updates.set(FIELD_IS_RELEASED, true),
					new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
			);

			if (updatedDoc == null) {
				// Thread was already released or doesn't exist
				clientSession.abortTransaction();
				throw new IllegalStateException("Thread is not active or already released: " + threadName);
			}

			// Get checkpoints for Tag (using thread_id)
			MongoCollection<Document> checkpointCollection = database.getCollection(CHECKPOINT_COLLECTION);
			String checkpointDocId = CHECKPOINT_PREFIX + threadId;
			Document checkpointDoc = checkpointCollection.find(clientSession, new BasicDBObject("_id", checkpointDocId))
					.first();

			Collection<Checkpoint> checkpoints = Collections.emptyList();
			if (checkpointDoc != null) {
				String checkpointsStr = checkpointDoc.getString(DOCUMENT_CONTENT_KEY);
				if (checkpointsStr != null) {
					checkpoints = deserializeCheckpoints(checkpointsStr);
				}
			}

			clientSession.commitTransaction();
			return new Tag(threadName, checkpoints);

		}
		catch (Exception e) {
			clientSession.abortTransaction();
			throw new RuntimeException(e);
		}
		finally {
			clientSession.close();
		}
	}

	@Override
	public boolean managedCheckpointsEnabled() {
		return managedStorage != null;
	}

	@Override
	public CheckpointStorage checkpointStorage(CheckpointBlobStore blobStore) {
		if (managedStorage == null) {
			throw new IllegalStateException("Activate managed checkpoints in storage, then recreate the saver");
		}
		if (blobStore == null) {
			return managedStorage;
		}
		if (!(blobStore instanceof MongoCheckpointBlobStore mongo) || !managedDatabase.sharesTransactionWith(mongo.database())) {
			throw new IllegalArgumentException("MongoDB checkpoint bodies require the same MongoClient and database as the saver");
		}
		return new MongoCheckpointStorage(this, managedDatabase, mongo);
	}

	public int pruneArchivedThreads(Duration retention, int batchSize) {
		if (managedStorage == null) {
			throw new IllegalStateException("Archive pruning requires managed MongoDB checkpoints");
		}
		return managedStorage.pruneArchivedThreads(retention, batchSize);
	}

	StateSerializer stateSerializer() {
		return stateSerializer;
	}

	static String threadName(RunnableConfig config) {
		return config.threadId().orElseThrow(() -> new IllegalArgumentException("MongoDB checkpoint requires a threadId"));
	}

	void fence(ClientSession session, RunnableConfig config) {
		var runLease = lease(config);
		if (runLease != null) {
			runLease.fence(session);
			return;
		}
		// Create or touch the same document that execution claims update. This
		// prevents a concurrent claim from slipping between the check and commit.
		var collection = database.getCollection(EXECUTION_LEASE_COLLECTION);
		var id = Filters.eq("_id", threadName(config));
		MongoCheckpointDatabase.retryMetadataInsert(() ->
			collection.updateOne(session, id, Updates.inc("writes", 1L), new UpdateOptions().upsert(true)));
		if (collection.find(session, Filters.and(id, MongoCheckpointDatabase.unexpired("expiresAt")))
				.projection(new Document("_id", 1)).first() != null) {
			throw new IllegalStateException("A durable graph execution is already active for thread '" + threadName(config) + "'");
		}
	}

	record LegacyThread(String generation, boolean released, List<Checkpoint> checkpoints) {
	}

	/** Drain old writers, publish the frozen legacy source, then recreate this saver. */
	public void activateManagedCheckpointWrites() {
		new MongoCheckpointDatabase(client, database.getName()).initialize();
		freezeAndPublish();
	}

	private MongoCollection<Document> bridgeModes() {
		return database.getCollection(BRIDGE_MODE_COLLECTION).withReadPreference(ReadPreference.primary())
			.withReadConcern(ReadConcern.MAJORITY).withWriteConcern(WriteConcern.MAJORITY);
	}

	private String readBridgeMode() {
		var marker = bridgeModes().find(Filters.eq("_id", BRIDGE_MODE_ID))
			.projection(Projections.include("legacySnapshot")).first();
		return marker == null ? null : Objects.requireNonNull(marker.getString("legacySnapshot"), "Invalid checkpoint mode");
	}

	private void requireCurrentCompatibilityMode() {
		if (CheckpointCutover.snapshot(readBridgeMode()) != null) {
			throw new IllegalStateException("Checkpoint storage is now managed. Recreate the saver after cutover.");
		}
	}

	private boolean supportsManagedStorage() {
		var hello = database.runCommand(new Document("hello", 1));
		return hello.getString("setName") != null && !"isdbgrid".equals(hello.getString("msg"));
	}

	private boolean hasNoLegacyStorage() {
		for (String collection : database.listCollectionNames()) {
			if (THREAD_META_COLLECTION.equals(collection) || CHECKPOINT_COLLECTION.equals(collection)) {
				return false;
			}
		}
		return true;
	}

	private static String frozenCollection(String snapshot, String collection) {
		return "checkpoint_bridge_" + snapshot.replace("-", "") + "_" + collection;
	}

	private String freezeAndPublish() {
		String snapshot = CheckpointCutover.snapshot(readBridgeMode());
		if (snapshot != null) {
			return snapshot;
		}
		String candidate = UUID.randomUUID().toString();
		freezeCollection(candidate, THREAD_META_COLLECTION);
		freezeCollection(candidate, CHECKPOINT_COLLECTION);
		// The copies are fully majority-committed before exposing them as a source.
		try {
			bridgeModes().updateOne(Filters.and(Filters.eq("_id", BRIDGE_MODE_ID),
					Filters.eq("legacySnapshot", CheckpointCutover.COMPATIBILITY)),
					Updates.set("legacySnapshot", candidate), new UpdateOptions().upsert(true));
		}
		catch (MongoWriteException ex) {
			if (ex.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
				throw ex;
			}
		}
		return Objects.requireNonNull(CheckpointCutover.snapshot(readBridgeMode()),
				"Checkpoint cutover marker was not published");
	}

	private void rememberCompatibility() {
		try {
			bridgeModes().updateOne(Filters.eq("_id", BRIDGE_MODE_ID),
					Updates.setOnInsert("legacySnapshot", CheckpointCutover.COMPATIBILITY), new UpdateOptions().upsert(true));
		}
		catch (MongoWriteException ex) {
			if (ex.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
				throw ex;
			}
		}
	}

	private void freezeCollection(String snapshot, String name) {
		var source = database.getCollection(name).withReadPreference(ReadPreference.primary())
			.withReadConcern(ReadConcern.MAJORITY);
		var target = database.getCollection(frozenCollection(snapshot, name)).withWriteConcern(WriteConcern.MAJORITY);
		try (var cursor = source.find().iterator()) {
			while (cursor.hasNext()) {
				target.insertOne(cursor.next());
			}
		}
	}

	LegacyThread legacyThread(ClientSession session, String thread) {
		var meta = database.getCollection(frozenCollection(legacySnapshot, THREAD_META_COLLECTION))
			.find(session, Filters.eq("_id", THREAD_META_PREFIX + thread)).first();
		if (meta == null || meta.getString(FIELD_THREAD_ID) == null) {
			return null;
		}
		String generation = meta.getString(FIELD_THREAD_ID);
		var checkpoint = database.getCollection(frozenCollection(legacySnapshot, CHECKPOINT_COLLECTION))
			.find(session, Filters.eq("_id", CHECKPOINT_PREFIX + generation)).first();
		try {
			var history = checkpoint == null ? List.<Checkpoint>of()
					: deserializeCheckpoints(checkpoint.getString(DOCUMENT_CONTENT_KEY));
			return new LegacyThread(generation, meta.getBoolean(FIELD_IS_RELEASED, false), history);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot read published MongoDB checkpoint history", ex);
		}
		catch (ClassNotFoundException ex) {
			throw new IllegalStateException("Cannot read published MongoDB checkpoint history", ex);
		}
	}

	/**
	 * Builder class for MongoSaver.
	 */
	public static class Builder {
		private MongoClient client;
		private StateSerializer stateSerializer;
		private String databaseName = DB_NAME;
		private Boolean managedCheckpoints;

		public Builder client(MongoClient client) {
			this.client = client;
			return this;
		}

		public Builder stateSerializer(StateSerializer stateSerializer) {
			this.stateSerializer = stateSerializer;
			return this;
		}

		/** Selects the checkpoint database. Defaults to the published MongoSaver database. */
		public Builder databaseName(String databaseName) {
			this.databaseName = Objects.requireNonNull(databaseName, "databaseName");
			return this;
		}

		/** Enables transactional records, external references and forks on a replica set. */
		public Builder managedCheckpoints(boolean enabled) {
			this.managedCheckpoints = enabled;
			return this;
		}

		/**
		 * Builds a new MongoSaver instance.
		 * @return a new MongoSaver instance
		 * @throws IllegalArgumentException if client or stateSerializer is null
		 */
		public MongoSaver build() {
			if (client == null) {
				throw new IllegalArgumentException("client cannot be null");
			}
			if (stateSerializer == null) {
				this.stateSerializer = StateGraph.DEFAULT_JACKSON_SERIALIZER;
			}
			return new MongoSaver(client, stateSerializer, databaseName, managedCheckpoints);
		}
	}

}
