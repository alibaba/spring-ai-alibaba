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

import java.time.Duration;
import java.util.Objects;
import java.util.function.Function;
import java.util.List;

import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexModel;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import org.bson.Document;
import org.bson.conversions.Bson;

import static com.mongodb.client.model.Filters.expr;

final class MongoCheckpointDatabase {

	static final String RECORDS = "managed_checkpoints";
	static final String CHUNKS = "checkpoint_blob_chunks";
	static final String PINS = "checkpoint_blob_pins";

	private static final TransactionOptions TRANSACTION = TransactionOptions.builder()
		.readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT).writeConcern(WriteConcern.MAJORITY)
		.build();

	private final MongoClient client;
	private final MongoDatabase database;

	final MongoCollection<Document> threads;
	final MongoCollection<Document> checkpoints;
	final MongoCollection<Document> archives;
	final MongoCollection<Document> versions;
	final MongoCollection<Document> chunks;
	final MongoCollection<Document> leases;
	final MongoCollection<Document> pins;
	final MongoCollection<Document> collectionModes;

	MongoCheckpointDatabase(MongoClient client, String databaseName) {
		this.client = Objects.requireNonNull(client, "client");
		this.database = client.getDatabase(Objects.requireNonNull(databaseName, "databaseName"))
			.withReadPreference(ReadPreference.primary()).withReadConcern(ReadConcern.MAJORITY)
			.withWriteConcern(WriteConcern.MAJORITY);
		this.threads = database.getCollection("managed_checkpoint_threads");
		this.checkpoints = database.getCollection(RECORDS);
		this.archives = database.getCollection("managed_checkpoint_archives");
		this.versions = database.getCollection("checkpoint_blob_versions");
		this.chunks = database.getCollection(CHUNKS);
		this.leases = database.getCollection("checkpoint_blob_leases");
		this.pins = database.getCollection(PINS);
		this.collectionModes = database.getCollection("checkpoint_blob_gc_modes");
	}

	void initialize() {
		var hello = database.runCommand(new Document("hello", 1));
		if (hello.getString("setName") == null || "isdbgrid".equals(hello.getString("msg"))) {
			throw new IllegalArgumentException("Managed MongoDB checkpoints require a replica set");
		}
		for (var collection : List.of(threads, checkpoints, archives, versions, chunks, leases, pins, collectionModes)) {
			try {
				database.createCollection(collection.getNamespace().getCollectionName());
			}
			catch (MongoException ex) {
				if (ex.getCode() != 48) { // NamespaceExists
					throw ex;
				}
			}
		}
		checkpoints.createIndexes(List.of(
				new IndexModel(Indexes.ascending("checkpointId"), new IndexOptions().unique(true)),
				new IndexModel(Indexes.compoundIndex(Indexes.ascending("generation"), Indexes.descending("sequence"))),
				new IndexModel(Indexes.ascending("references")), new IndexModel(Indexes.ascending("childIds"))));
		archives.createIndex(Indexes.ascending("archivedAt"));
		versions.createIndex(Indexes.ascending("_id.namespace", "orphanedAt"));
		chunks.createIndex(Indexes.ascending("body", "part"), new IndexOptions().unique(true));
		leases.createIndex(Indexes.ascending("expiresAt"));
		pins.createIndexes(List.of(new IndexModel(Indexes.ascending("body")), new IndexModel(Indexes.ascending("leaseId"))));
	}

	boolean sharesTransactionWith(MongoCheckpointDatabase other) {
		return client == other.client && database.getName().equals(other.database.getName());
	}

	<T> T transaction(Function<ClientSession, T> action) {
		try (var session = client.startSession()) {
			// The driver retries transient transaction failures and ambiguous commit replies.
			return session.withTransaction(() -> action.apply(session), TRANSACTION);
		}
	}

	/** Only use for a known metadata key that a competing transaction may have created. */
	static void retryMetadataInsert(Runnable writer) {
		try {
			writer.run();
		}
		catch (MongoException ex) {
			if (ex.getCode() == 11000) {
				ex.addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
			}
			throw ex;
		}
	}

	static Document expiry(Duration lifetime) {
		return new Document("$add", List.of("$$NOW", lifetime.toMillis()));
	}

	static Bson unexpired(String field) {
		return expr(new Document("$gt", List.of("$" + field, "$$NOW")));
	}

	static Bson olderThan(String field, Duration age) {
		return expr(new Document("$lte", List.of("$" + field, new Document("$subtract", List.of("$$NOW", age.toMillis())))));
	}

}
