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
package com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql;

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage.GarbageCollector;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores checkpoint bodies in PostgreSQL. Use a stable, application-scoped namespace
 * for each set of checkpoints. Bodies can be shared by checkpoints in that namespace.
 */
public final class PostgresCheckpointBlobStore implements CheckpointBlobStore, GarbageCollector {

	private static final Logger logger = LoggerFactory.getLogger(PostgresCheckpointBlobStore.class);

	private static final Duration RUN_LEASE_DURATION = Duration.ofSeconds(90);

	private static final Duration DEFAULT_SNAPSHOT_LIFETIME = Duration.ofMinutes(10);

	static final String WRITE_FORMAT_INSTALLED =
			"to_regclass(format('%I.graph_checkpoint_write_format', current_schema())) IS NOT NULL";

	private static final String CREATE_BLOBS = """
			CREATE TABLE IF NOT EXISTS graph_checkpoint_blob (
			    namespace text NOT NULL,
			    version text NOT NULL,
			    body bytea NOT NULL,
			    orphaned_at timestamptz,
			    PRIMARY KEY (namespace, version)
			);
			ALTER TABLE graph_checkpoint_blob ADD COLUMN IF NOT EXISTS orphaned_at timestamptz;
			CREATE INDEX IF NOT EXISTS graph_checkpoint_blob_gc_idx
			    ON graph_checkpoint_blob(namespace, orphaned_at, version);
			""";

	private static final String CREATE_MAINTENANCE = """
			ALTER TABLE GraphCheckpoint ADD COLUMN IF NOT EXISTS checkpoint_revision bigint NOT NULL DEFAULT 0;
			CREATE TABLE IF NOT EXISTS graph_checkpoint_blob_ref (
			    checkpoint_seq bigint NOT NULL REFERENCES GraphCheckpoint(checkpoint_seq) ON DELETE CASCADE,
			    namespace text NOT NULL,
			    version text NOT NULL,
			    PRIMARY KEY (checkpoint_seq, namespace, version),
			    FOREIGN KEY (namespace, version) REFERENCES graph_checkpoint_blob ON DELETE RESTRICT
			);
			CREATE INDEX IF NOT EXISTS graph_checkpoint_blob_ref_version_idx
			    ON graph_checkpoint_blob_ref(namespace, version);
			CREATE TABLE IF NOT EXISTS graph_checkpoint_child_ref (
			    parent_seq bigint NOT NULL REFERENCES GraphCheckpoint(checkpoint_seq) ON DELETE CASCADE,
			    child_checkpoint_id uuid NOT NULL REFERENCES GraphCheckpoint(checkpoint_id) ON DELETE RESTRICT,
			    PRIMARY KEY (parent_seq, child_checkpoint_id)
			);
			CREATE INDEX IF NOT EXISTS graph_checkpoint_child_ref_child_idx
			    ON graph_checkpoint_child_ref(child_checkpoint_id);
			CREATE TABLE IF NOT EXISTS graph_checkpoint_blob_lease (
			    lease_id uuid PRIMARY KEY,
			    namespace text NOT NULL,
			    expires_at timestamptz NOT NULL
			);
			CREATE INDEX IF NOT EXISTS graph_checkpoint_blob_lease_expiry_idx
			    ON graph_checkpoint_blob_lease(namespace, expires_at);
			CREATE TABLE IF NOT EXISTS graph_checkpoint_blob_pin (
			    lease_id uuid NOT NULL REFERENCES graph_checkpoint_blob_lease ON DELETE CASCADE,
			    namespace text NOT NULL,
			    version text NOT NULL,
			    PRIMARY KEY (lease_id, namespace, version),
			    FOREIGN KEY (namespace, version) REFERENCES graph_checkpoint_blob ON DELETE RESTRICT
			);
			CREATE INDEX IF NOT EXISTS graph_checkpoint_blob_pin_version_idx
			    ON graph_checkpoint_blob_pin(namespace, version);
			CREATE TABLE IF NOT EXISTS graph_checkpoint_blob_gc_enabled (namespace text PRIMARY KEY);
			CREATE TABLE IF NOT EXISTS graph_checkpoint_write_format (
			    singleton boolean PRIMARY KEY CHECK (singleton),
			    legacy boolean
			);
			INSERT INTO graph_checkpoint_write_format(singleton) VALUES (true) ON CONFLICT DO NOTHING;
			CREATE OR REPLACE FUNCTION graph_advance_checkpoint_revision() RETURNS trigger
			LANGUAGE plpgsql AS $function$
			BEGIN
			    NEW.checkpoint_revision := OLD.checkpoint_revision + 1;
			    RETURN NEW;
			END
			$function$;
			DROP TRIGGER IF EXISTS graph_checkpoint_revision ON GraphCheckpoint;
			CREATE TRIGGER graph_checkpoint_revision BEFORE UPDATE OF state_data ON GraphCheckpoint
			    FOR EACH ROW EXECUTE FUNCTION graph_advance_checkpoint_revision();
			CREATE OR REPLACE FUNCTION graph_register_checkpoint_blob_refs() RETURNS trigger
			LANGUAGE plpgsql SET search_path FROM CURRENT AS $function$
			DECLARE
			    refs jsonb := NEW.state_data -> 'blobReferences';
			    child_ids jsonb := coalesce(NEW.state_data -> 'childCheckpoints', '[]'::jsonb);
			    legacy_mode boolean;
			BEGIN
			    IF current_setting('transaction_isolation') = 'read committed' THEN
			        SELECT legacy INTO legacy_mode FROM graph_checkpoint_write_format WHERE singleton;
			    ELSE
			        -- Locking exposes a concurrent cutover to an older transaction snapshot.
			        SELECT legacy INTO legacy_mode FROM graph_checkpoint_write_format WHERE singleton FOR SHARE;
			    END IF;
			    IF NOT FOUND THEN
			        RAISE EXCEPTION 'Checkpoint write mode unavailable; retry in a new transaction';
			    END IF;
			    IF refs IS NULL THEN
			        IF legacy_mode IS NOT TRUE
			            OR EXISTS (SELECT 1 FROM graph_checkpoint_blob_gc_enabled)
			            OR (TG_OP = 'UPDATE' AND OLD.state_data ? 'blobReferences') THEN
			            RAISE EXCEPTION 'This schema requires checkpoint-v1 writes with a references manifest';
			        END IF;
			        RETURN NEW;
			    END IF;
			    IF legacy_mode IS TRUE THEN
			        RAISE EXCEPTION 'This schema is in legacy checkpoint write mode';
			    END IF;
			    DELETE FROM graph_checkpoint_blob_ref r WHERE r.checkpoint_seq = NEW.checkpoint_seq
			        AND NOT EXISTS (SELECT 1 FROM jsonb_to_recordset(refs) AS x(namespace text, version text)
			                        WHERE x.namespace = r.namespace AND x.version = r.version);
			    INSERT INTO graph_checkpoint_blob_ref
			        SELECT NEW.checkpoint_seq, x.namespace, x.version
			        FROM jsonb_to_recordset(refs) AS x(namespace text, version text)
			        ORDER BY x.namespace, x.version ON CONFLICT DO NOTHING;
			    UPDATE graph_checkpoint_blob b SET orphaned_at = NULL
			        FROM jsonb_to_recordset(refs) AS x(namespace text, version text)
			        WHERE b.namespace = x.namespace AND b.version = x.version AND b.orphaned_at IS NOT NULL;
			    DELETE FROM graph_checkpoint_child_ref r WHERE r.parent_seq = NEW.checkpoint_seq
			        AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(child_ids) AS x(id)
			                        WHERE x.id::uuid = r.child_checkpoint_id);
			    INSERT INTO graph_checkpoint_child_ref(parent_seq, child_checkpoint_id)
			        SELECT NEW.checkpoint_seq, x.id::uuid FROM jsonb_array_elements_text(child_ids) AS x(id)
			        ORDER BY x.id ON CONFLICT DO NOTHING;
			    RETURN NEW;
			END
			$function$;
			DROP TRIGGER IF EXISTS graph_checkpoint_blob_refs ON GraphCheckpoint;
			CREATE TRIGGER graph_checkpoint_blob_refs
			    AFTER INSERT OR UPDATE OF state_data ON GraphCheckpoint
			    FOR EACH ROW EXECUTE FUNCTION graph_register_checkpoint_blob_refs();
			""";

	private static final String CREATE_ARCHIVE_MAINTENANCE = """
			ALTER TABLE GraphThread ADD COLUMN IF NOT EXISTS archived_at timestamptz;
			CREATE INDEX IF NOT EXISTS graph_checkpoint_archived_threads_idx
			    ON GraphThread(archived_at, thread_id) WHERE is_released AND archived_at IS NOT NULL;
			CREATE OR REPLACE FUNCTION graph_stamp_checkpoint_archive() RETURNS trigger
			LANGUAGE plpgsql AS $function$
			BEGIN
			    NEW.archived_at := clock_timestamp();
			    RETURN NEW;
			END
			$function$;
			DROP TRIGGER IF EXISTS graph_checkpoint_archive ON GraphThread;
			CREATE TRIGGER graph_checkpoint_archive BEFORE UPDATE OF is_released ON GraphThread
			    FOR EACH ROW WHEN (NOT OLD.is_released AND NEW.is_released)
			    EXECUTE FUNCTION graph_stamp_checkpoint_archive();
			""";

	private final DataSource dataSource;

	private final String namespace;

	private final MeterRegistry meters;

	private final Duration snapshotLifetime;

	public PostgresCheckpointBlobStore(DataSource dataSource, String namespace) {
		this(dataSource, namespace, Metrics.globalRegistry, DEFAULT_SNAPSHOT_LIFETIME);
	}

	public PostgresCheckpointBlobStore(DataSource dataSource, String namespace, MeterRegistry meters,
			Duration snapshotLifetime) {
		this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
		this.namespace = Objects.requireNonNull(namespace, "namespace");
		this.meters = Objects.requireNonNull(meters, "meters");
		this.snapshotLifetime = Objects.requireNonNull(snapshotLifetime, "snapshotLifetime");
		if (namespace.isBlank()) {
			throw new IllegalArgumentException("Checkpoint blob namespace must not be blank");
		}
		if (snapshotLifetime.toMillis() <= 0) {
			throw new IllegalArgumentException("Checkpoint snapshot lifetime must be positive");
		}
	}

	/** Creates the blob table. May also be provisioned by a database migration. */
	public void initialize() {
		try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute(CREATE_BLOBS);
			if (!connection.getAutoCommit()) {
				connection.commit();
			}
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot initialize the PostgreSQL checkpoint blob table", ex);
		}
	}

	static void initializeSchema(Connection connection) throws SQLException {
		if (!archiveSchemaInitialized(connection)) {
			try (var statement = connection.createStatement()) {
				statement.execute("LOCK TABLE GraphThread IN ACCESS EXCLUSIVE MODE");
				if (!archiveSchemaInitialized(connection)) {
					statement.execute(CREATE_ARCHIVE_MAINTENANCE);
				}
			}
			connection.commit();
		}
		if (schemaInitialized(connection)) {
			return;
		}
		try (var statement = connection.createStatement()) {
			statement.execute("LOCK TABLE GraphCheckpoint IN SHARE ROW EXCLUSIVE MODE");
			if (!schemaInitialized(connection)) {
				statement.execute(CREATE_BLOBS);
				statement.execute(CREATE_MAINTENANCE);
			}
		}
	}

	private static boolean archiveSchemaInitialized(Connection connection) throws SQLException {
		try (var statement = connection.createStatement();
				var rows = statement.executeQuery("""
						SELECT 1 FROM pg_trigger
						WHERE tgrelid = 'graphthread'::regclass AND tgname = 'graph_checkpoint_archive'
						""")) {
			return rows.next();
		}
	}

	private static boolean schemaInitialized(Connection connection) throws SQLException {
		try (var statement = connection.createStatement();
				var rows = statement.executeQuery("""
						SELECT 1 FROM pg_trigger
						WHERE tgrelid = 'graphcheckpoint'::regclass AND tgname = 'graph_checkpoint_blob_refs'
						    AND to_regclass(format('%%I.graph_checkpoint_child_ref', current_schema())) IS NOT NULL
						    AND %s
						""".formatted(WRITE_FORMAT_INSTALLED))) {
			return rows.next();
		}
	}

	void requireDataSource(DataSource saverDataSource) {
		if (dataSource != saverDataSource) {
			throw new IllegalArgumentException("PostgreSQL checkpoint and blob store must share the same DataSource");
		}
	}

	void observeRestore(long started, boolean success) {
		meters.timer("spring.ai.alibaba.checkpoint.restore", "backend", "postgresql", "result",
				success ? "success" : "failure").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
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
		try (var connection = dataSource.getConnection()) {
			connection.setAutoCommit(false);
			ensureVersion(connection, version, body);
			connection.commit();
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot write checkpoint blob " + version, ex);
		}
	}

	/** Returns the inserted byte count, or -1 when reusing a stored version. */
	private int ensureVersion(Connection connection, String version, byte[] body) throws SQLException {
		if (lockVersion(connection, version)) {
			return -1;
		}
		if (body == null) {
			meters.counter("spring.ai.alibaba.checkpoint.blob.missing", "operation", "write").increment();
			throw new IllegalStateException("Missing checkpoint blob " + version + " in namespace " + namespace);
		}
		try (var statement = connection.prepareStatement("""
				INSERT INTO graph_checkpoint_blob (namespace, version, body)
				VALUES (?, ?, ?) ON CONFLICT (namespace, version) DO NOTHING
				""")) {
			statement.setString(1, namespace);
			statement.setString(2, version);
			statement.setBytes(3, body);
			int inserted = statement.executeUpdate();
			if (inserted != 0) {
				return body.length;
			}
			if (lockVersion(connection, version)) {
				return -1;
			}
			throw new SQLException("Concurrent checkpoint blob removal; retry the transaction", "40001");
		}
	}

	WriteStats ensureVersions(Connection connection, Collection<Reference> references, Map<String, byte[]> bodies)
			throws SQLException {
		long insertedBytes = 0;
		int reused = 0;
		int deduplicated = 0;
		for (Reference reference : references.stream().sorted().toList()) {
			requireNamespace(reference);
			byte[] body = bodies.get(reference.version());
			int bytes = ensureVersion(connection, reference.version(), body);
			insertedBytes += Math.max(0, bytes);
			if (body == null) {
				reused++;
			}
			else if (bytes < 0) {
				deduplicated++;
			}
		}
		return new WriteStats(insertedBytes, reused, deduplicated);
	}

	private void requireNamespace(Reference reference) {
		if (!namespace.equals(reference.namespace())) {
			throw new IllegalArgumentException("Checkpoint blob reference belongs to a different namespace");
		}
	}

	private boolean lockVersion(Connection connection, String version) throws SQLException {
		try (var statement = connection.prepareStatement(
				"SELECT 1 FROM graph_checkpoint_blob WHERE namespace = ? AND version = ? FOR KEY SHARE")) {
			statement.setString(1, namespace);
			statement.setString(2, version);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	record WriteStats(long insertedBytes, int reused, int deduplicated) {
	}

	void observeWrite(long started, long checkpointBytes, long encodedBytes, WriteStats stats) {
		meters.timer("spring.ai.alibaba.checkpoint.commit", "backend", "postgresql", "result",
				stats == null ? "failure" : "success").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
		if (stats != null) {
			meters.summary("spring.ai.alibaba.checkpoint.encoded.bytes").record(checkpointBytes);
			meters.summary("spring.ai.alibaba.checkpoint.blob.encoded.bytes").record(encodedBytes);
			meters.counter("spring.ai.alibaba.checkpoint.blob.inserted.bytes").increment(stats.insertedBytes());
			meters.counter("spring.ai.alibaba.checkpoint.blob.reused", "kind", "reference").increment(stats.reused());
			meters.counter("spring.ai.alibaba.checkpoint.blob.reused", "kind", "content").increment(stats.deduplicated());
		}
	}

	void observeReferenceFailure(String operation) {
		meters.counter("spring.ai.alibaba.checkpoint.blob.references.failed", "operation", operation).increment();
	}

	@Override
	public byte[] get(String version) {
		return readBody(version, null);
	}

	private byte[] readBody(String version, UUID leaseId) {
		String sql = "SELECT body FROM graph_checkpoint_blob WHERE namespace = ? AND version = ?";
		if (leaseId != null) {
			sql += """
					 AND EXISTS (SELECT 1 FROM graph_checkpoint_blob_pin p
					     JOIN graph_checkpoint_blob_lease l USING (lease_id)
					     WHERE p.namespace = graph_checkpoint_blob.namespace
					       AND p.version = graph_checkpoint_blob.version
					       AND l.lease_id = ? AND l.expires_at > clock_timestamp())
					""";
		}
		long start = System.nanoTime();
		byte[] body = null;
		try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
			statement.setString(1, namespace);
			statement.setString(2, version);
			if (leaseId != null) {
				statement.setObject(3, leaseId);
			}
			try (var rows = statement.executeQuery()) {
				if (rows.next()) {
					body = rows.getBytes(1);
					meters.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").increment(body.length);
					return body;
				}
			}
			if (leaseId != null && !leaseAlive(connection, leaseId)) {
				meters.counter("spring.ai.alibaba.checkpoint.blob.lease.expired", "operation", "read").increment();
				throw new IllegalStateException("Checkpoint snapshot lease expired, refresh the snapshot");
			}
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot read checkpoint blob " + version, ex);
		}
		finally {
			meters.timer("spring.ai.alibaba.checkpoint.blob.read", "result", body == null ? "failure" : "success")
				.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
		}
		meters.counter("spring.ai.alibaba.checkpoint.blob.missing", "operation", leaseId == null ? "read" : "leased_read")
			.increment();
		throw new IllegalStateException("Checkpoint blob is missing: " + version + " in namespace " + namespace);
	}

	private boolean leaseAlive(Connection connection, UUID leaseId) throws SQLException {
		try (var statement = connection.prepareStatement("""
				SELECT 1 FROM graph_checkpoint_blob_lease
				WHERE lease_id = ? AND namespace = ? AND expires_at > clock_timestamp()
				""")) {
			statement.setObject(1, leaseId);
			statement.setString(2, namespace);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	public ReadLease openRunLease(boolean resume) {
		var lease = new ReadLease(resume);
		try (var connection = dataSource.getConnection()) {
			connection.setAutoCommit(false);
			lease.create(connection, RUN_LEASE_DURATION);
			connection.commit();
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot open checkpoint blob read lease", ex);
		}
		lease.renewal = Flux.interval(RUN_LEASE_DURATION.dividedBy(3))
			.concatMap(tick -> Mono.fromCallable(() -> lease.extend(RUN_LEASE_DURATION))
				.subscribeOn(Schedulers.boundedElastic()).onErrorResume(error -> {
					logger.warn("Checkpoint blob lease renewal failed", error);
					return Mono.just(true);
				}))
			.takeWhile(Boolean::booleanValue)
			.subscribe(ignored -> { }, error -> logger.warn("Checkpoint blob lease renewal stopped", error));
		return lease;
	}

	public boolean ownsRunLease(ReadLease lease) {
		return lease != null && lease.owner() == this && lease.renewal != null && !lease.closed.get();
	}

	ReadLease viewLease(Connection connection) throws SQLException {
		var lease = new ReadLease(false);
		lease.create(connection, snapshotLifetime);
		return lease;
	}

	public final class ReadLease implements CheckpointStorage.ReadLease {

		private final UUID id = UUID.randomUUID();

		private final AtomicLong reads = new AtomicLong();

		private final AtomicLong bytesRead = new AtomicLong();

		private final boolean resume;

		private final AtomicBoolean closed = new AtomicBoolean();

		private final AtomicBoolean pinned = new AtomicBoolean();

		private Disposable renewal;

		private ReadLease(boolean resume) {
			this.resume = resume;
		}

		private PostgresCheckpointBlobStore owner() {
			return PostgresCheckpointBlobStore.this;
		}

		private void create(Connection connection, Duration lifetime) throws SQLException {
			try (var statement = connection.prepareStatement("""
					INSERT INTO graph_checkpoint_blob_lease(lease_id, namespace, expires_at)
					VALUES (?, ?, clock_timestamp() + ? * interval '1 millisecond')
					""")) {
				statement.setObject(1, id);
				statement.setString(2, namespace);
				statement.setLong(3, lifetime.toMillis());
				statement.executeUpdate();
			}
		}

		void pin(Connection connection, Collection<Reference> references) throws SQLException {
			try (var statement = connection.prepareStatement("""
					SELECT 1 FROM graph_checkpoint_blob_lease
					WHERE lease_id = ? AND namespace = ? AND expires_at > clock_timestamp() FOR KEY SHARE
					""")) {
				statement.setObject(1, id);
				statement.setString(2, namespace);
				try (var rows = statement.executeQuery()) {
					if (!rows.next()) {
						meters.counter("spring.ai.alibaba.checkpoint.blob.lease.expired", "operation", "pin").increment();
						throw new IllegalStateException("Checkpoint blob read lease has expired");
					}
				}
			}
			try (var insert = connection.prepareStatement("""
					INSERT INTO graph_checkpoint_blob_pin(lease_id, namespace, version)
					VALUES (?, ?, ?) ON CONFLICT DO NOTHING
					""");
					var unmark = connection.prepareStatement("""
							UPDATE graph_checkpoint_blob SET orphaned_at = NULL
							WHERE namespace = ? AND version = ? AND orphaned_at IS NOT NULL
							""")) {
				for (Reference reference : references.stream().sorted().toList()) {
					requireNamespace(reference);
					insert.setObject(1, id);
					insert.setString(2, namespace);
					insert.setString(3, reference.version());
					insert.executeUpdate();
					unmark.setString(1, namespace);
					unmark.setString(2, reference.version());
					unmark.executeUpdate();
				}
				if (!references.isEmpty()) {
					pinned.set(true);
				}
			}
		}

		private boolean extend(Duration lifetime) throws SQLException {
			try (var connection = dataSource.getConnection();
					var statement = connection.prepareStatement("""
							UPDATE graph_checkpoint_blob_lease
							SET expires_at = clock_timestamp() + ? * interval '1 millisecond'
							WHERE lease_id = ? AND expires_at > clock_timestamp()
							""")) {
				statement.setLong(1, lifetime.toMillis());
				statement.setObject(2, id);
				boolean renewed = statement.executeUpdate() != 0;
				if (!connection.getAutoCommit()) {
					connection.commit();
				}
				return renewed;
			}
		}

		@Override
		public byte[] get(String version) {
			reads.incrementAndGet();
			byte[] result = readBody(version, id);
			bytesRead.addAndGet(result.length);
			return result;
		}

		@Override
		public void close() {
			if (renewal != null && closed.compareAndSet(false, true)) {
				renewal.dispose();
				try {
					if (pinned.get()) {
						// Emitted snapshots may still be held by the caller after the run terminates.
						extend(snapshotLifetime);
					}
					else {
						release();
					}
				}
				catch (SQLException ex) {
					logger.warn("Could not set checkpoint snapshot lease expiry", ex);
				}
				if (resume) {
					meters.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").record(reads.get());
					meters.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").record(bytesRead.get());
				}
			}
		}

		private void release() throws SQLException {
			try (var connection = dataSource.getConnection();
					var statement = connection.prepareStatement("DELETE FROM graph_checkpoint_blob_lease WHERE lease_id = ?")) {
				statement.setObject(1, id);
				statement.executeUpdate();
				if (!connection.getAutoCommit()) {
					connection.commit();
				}
			}
		}

	}

	/** Enables physical deletion after all writers can register checkpoint references. */
	@Override
	public void setDeletionEnabled(boolean enabled) {
		String sql = enabled
				? "INSERT INTO graph_checkpoint_blob_gc_enabled(namespace) VALUES (?) ON CONFLICT DO NOTHING"
				: "DELETE FROM graph_checkpoint_blob_gc_enabled WHERE namespace = ?";
		try (var connection = dataSource.getConnection()) {
			connection.setAutoCommit(false);
			if (enabled) {
				// Drain old writers before enabling the trigger's mandatory manifest check.
				try (var statement = connection.createStatement()) {
					statement.execute("LOCK TABLE GraphCheckpoint IN SHARE ROW EXCLUSIVE MODE");
					// Updating the gate also fences writers with an older repeatable-read snapshot.
					try (var rows = statement.executeQuery("""
							UPDATE graph_checkpoint_write_format SET legacy = legacy
							WHERE singleton AND legacy IS NOT TRUE RETURNING singleton
							""")) {
						if (!rows.next()) {
							throw new IllegalStateException("Activate checkpoint-v1 before enabling checkpoint blob deletion");
						}
					}
				}
			}
			try (var statement = connection.prepareStatement(sql)) {
				statement.setString(1, namespace);
				statement.executeUpdate();
			}
			connection.commit();
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot change checkpoint blob deletion mode", ex);
		}
	}

	public record CollectionResult(boolean deletionEnabled, long candidates, long candidateBytes,
			long oldestCandidateSeconds, long deleted, long deletedBytes) implements GarbageCollector.Result {
	}

	/**
	 * Starts a sequential collection job on the bounded elastic scheduler. A failed
	 * pass is retried at the next interval. Physical deletion remains controlled by
	 * the database. Dispose the returned job on shutdown.
	 */
	@Override
	public Disposable scheduleGarbageCollection(Duration interval, Duration grace, int batchSize) {
		Objects.requireNonNull(interval, "interval");
		if (interval.toMillis() <= 0) {
			throw new IllegalArgumentException("Checkpoint blob collection interval must be positive");
		}
		validateCollectionOptions(grace, batchSize);
		return Mono.fromRunnable(() -> collectGarbage(grace, batchSize))
			.subscribeOn(Schedulers.boundedElastic())
			.onErrorResume(Exception.class, ex -> {
				logger.warn("PostgreSQL checkpoint blob collection failed for namespace {}", namespace, ex);
				return Mono.empty();
			})
			.repeatWhen(completed -> completed.delayElements(interval))
			.delaySubscription(interval)
			.subscribe();
	}

	private static final String UNREFERENCED = """
			NOT EXISTS (SELECT 1 FROM graph_checkpoint_blob_ref r WHERE r.namespace = b.namespace AND r.version = b.version)
			AND NOT EXISTS (SELECT 1 FROM graph_checkpoint_blob_pin p WHERE p.namespace = b.namespace AND p.version = b.version)
			""";

	/** Runs one bounded collection pass. The default mode marks candidates and reports counts. */
	@Override
	public CollectionResult collectGarbage(Duration grace, int batchSize) {
		validateCollectionOptions(grace, batchSize);
		long start = System.nanoTime();
		try (var connection = dataSource.getConnection()) {
			connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			connection.setAutoCommit(false);
			boolean deletion = deletionEnabled(connection);
			reapExpiredLeases(connection, batchSize);
			long deleted = 0;
			long deletedBytes = 0;
			for (Candidate candidate : claimCandidates(connection, grace, batchSize, deletion)) {
				if (candidate.marked()) {
					if (deleteCandidate(connection, candidate.version()) != 0) {
						deleted++;
						deletedBytes += candidate.bytes();
					}
				}
				else {
					markCandidate(connection, candidate.version());
				}
			}
			connection.commit();
			// Reporting can scan many rows. Release the collection locks first.
			connection.setAutoCommit(true);
			var result = summarizeCandidates(connection, deletion, deleted, deletedBytes);
			observeCollection(result, start);
			return result;
		}
		catch (SQLException ex) {
			meters.timer("spring.ai.alibaba.checkpoint.blob.gc", "result", "failure")
				.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
			throw new IllegalStateException("Cannot collect PostgreSQL checkpoint blobs", ex);
		}
	}

	private static void validateCollectionOptions(Duration grace, int batchSize) {
		if (grace.isNegative() || batchSize <= 0) {
			throw new IllegalArgumentException("Checkpoint blob grace must be nonnegative and batch size positive");
		}
	}

	private boolean deletionEnabled(Connection connection) throws SQLException {
		try (var statement = connection.prepareStatement(
				"SELECT 1 FROM graph_checkpoint_blob_gc_enabled WHERE namespace = ? FOR KEY SHARE")) {
			statement.setString(1, namespace);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	private void reapExpiredLeases(Connection connection, int limit) throws SQLException {
		try (var statement = connection.prepareStatement("""
				DELETE FROM graph_checkpoint_blob_lease WHERE lease_id IN (
				    SELECT lease_id FROM graph_checkpoint_blob_lease
				    WHERE namespace = ? AND expires_at <= clock_timestamp()
				    ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED)
				""")) {
			statement.setString(1, namespace);
			statement.setInt(2, limit);
			statement.executeUpdate();
		}
	}

	private record Candidate(String version, long bytes, boolean marked) {
	}

	private Collection<Candidate> claimCandidates(Connection connection, Duration grace, int limit, boolean deletion)
			throws SQLException {
		try (var statement = connection.prepareStatement("""
				SELECT b.version, octet_length(b.body), b.orphaned_at IS NOT NULL
				FROM graph_checkpoint_blob b WHERE b.namespace = ?
				    AND (b.orphaned_at IS NULL OR (? AND b.orphaned_at <= clock_timestamp() - ? * interval '1 millisecond'))
				    AND %s
				ORDER BY b.orphaned_at NULLS LAST, b.version LIMIT ? FOR UPDATE OF b SKIP LOCKED
				""".formatted(UNREFERENCED))) {
			statement.setString(1, namespace);
			statement.setBoolean(2, deletion);
			statement.setLong(3, grace.toMillis());
			statement.setInt(4, limit);
			var candidates = new ArrayList<Candidate>();
			try (var rows = statement.executeQuery()) {
				while (rows.next()) {
					candidates.add(new Candidate(rows.getString(1), rows.getLong(2), rows.getBoolean(3)));
				}
			}
			return candidates;
		}
	}

	private int deleteCandidate(Connection connection, String version) throws SQLException {
		return mutateCandidate(connection, version, "DELETE FROM graph_checkpoint_blob b");
	}

	private void markCandidate(Connection connection, String version) throws SQLException {
		mutateCandidate(connection, version, "UPDATE graph_checkpoint_blob b SET orphaned_at = clock_timestamp()");
	}

	private int mutateCandidate(Connection connection, String version, String operation) throws SQLException {
		// Use a new READ COMMITTED snapshot while holding the lock obtained by claimCandidates.
		try (var statement = connection.prepareStatement(
				operation + " WHERE b.namespace = ? AND b.version = ? AND " + UNREFERENCED)) {
			statement.setString(1, namespace);
			statement.setString(2, version);
			return statement.executeUpdate();
		}
	}

	private CollectionResult summarizeCandidates(Connection connection, boolean deletion, long deleted, long bytes)
			throws SQLException {
		try (var statement = connection.prepareStatement("""
				SELECT count(*), coalesce(sum(octet_length(b.body)), 0),
				    coalesce(extract(epoch FROM clock_timestamp() - min(b.orphaned_at)), 0)
				FROM graph_checkpoint_blob b WHERE b.namespace = ? AND %s
				""".formatted(UNREFERENCED))) {
			statement.setString(1, namespace);
			try (var rows = statement.executeQuery()) {
				rows.next();
				return new CollectionResult(deletion, rows.getLong(1), rows.getLong(2), rows.getLong(3), deleted, bytes);
			}
		}
	}

	private void observeCollection(CollectionResult result, long start) {
		meters.timer("spring.ai.alibaba.checkpoint.blob.gc", "result", "success")
			.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
		meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted").increment(result.deleted());
		meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted.bytes").increment(result.deletedBytes());
		meters.summary("spring.ai.alibaba.checkpoint.blob.gc.candidates").record(result.candidates());
		meters.summary("spring.ai.alibaba.checkpoint.blob.gc.candidate.bytes").record(result.candidateBytes());
		meters.summary("spring.ai.alibaba.checkpoint.blob.gc.oldest.seconds").record(result.oldestCandidateSeconds());
	}

}
