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
package com.alibaba.cloud.ai.graph.checkpoint.savers.mysql;

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Immutable checkpoint bodies, read leases and garbage collection for a managed MySQL saver. */
public final class MysqlCheckpointBlobStore implements CheckpointBlobStore, CheckpointStorage.GarbageCollector {

	private static final Logger logger = LoggerFactory.getLogger(MysqlCheckpointBlobStore.class);

	private static final Duration RUN_LEASE = Duration.ofMinutes(2);
	private static final Duration DEFAULT_SNAPSHOT_LIFETIME = Duration.ofMinutes(15);

	private static final String UNREFERENCED = """
			NOT EXISTS (SELECT 1 FROM GRAPH_CHECKPOINT_BLOB_REF r
			    WHERE r.namespace = b.namespace AND r.version = b.version)
			AND NOT EXISTS (SELECT 1 FROM GRAPH_CHECKPOINT_BLOB_PIN p
			    WHERE p.namespace = b.namespace AND p.version = b.version)
			""";

	private final DataSource dataSource;
	private final String namespace;
	private final MeterRegistry meters;
	private final Duration snapshotLifetime;

	public MysqlCheckpointBlobStore(DataSource dataSource, String namespace) {
		this(dataSource, namespace, Metrics.globalRegistry, DEFAULT_SNAPSHOT_LIFETIME);
	}

	public MysqlCheckpointBlobStore(DataSource dataSource, String namespace, MeterRegistry meters,
			Duration snapshotLifetime) {
		this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
		this.namespace = Objects.requireNonNull(namespace, "namespace");
		this.meters = Objects.requireNonNull(meters, "meters");
		this.snapshotLifetime = Objects.requireNonNull(snapshotLifetime, "snapshotLifetime");
		if (namespace.isBlank() || !namespace.equals(namespace.strip()) || namespace.length() > 191) {
			throw new IllegalArgumentException("MySQL checkpoint blob namespace must contain 1 to 191 characters without surrounding whitespace");
		}
		if (snapshotLifetime.toMillis() <= 0) {
			throw new IllegalArgumentException("Checkpoint snapshot lifetime must be positive");
		}
	}

	@Override
	public String namespace() {
		return namespace;
	}

	@Override
	public boolean requiresManagedSaver() {
		return true;
	}

	boolean usesDataSource(DataSource candidate) {
		return dataSource == candidate;
	}

	@Override
	public void putIfAbsent(String version, byte[] body) {
		try (var connection = dataSource.getConnection()) {
			MysqlCheckpointSchema.begin(connection);
			MysqlCheckpointSchema.lockGuard(connection, false);
			store(connection, version, Objects.requireNonNull(body, "body"));
			unmark(connection, List.of(new Reference(namespace, version)));
			connection.commit();
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot write MySQL checkpoint body " + version, ex);
		}
	}

	@Override
	public byte[] get(String version) {
		return readBody(version, null);
	}

	private byte[] readBody(String version, String lease) {
		String sql = "SELECT b.body FROM GRAPH_CHECKPOINT_BLOB b WHERE b.namespace = ? AND b.version = ?";
		if (lease != null) {
			sql += """
					 AND EXISTS (SELECT 1 FROM GRAPH_CHECKPOINT_BLOB_PIN p
					    JOIN GRAPH_CHECKPOINT_BLOB_LEASE l ON l.lease_id = p.lease_id
					    WHERE p.lease_id = ? AND l.expires_at > UTC_TIMESTAMP(6)
					      AND p.namespace = b.namespace AND p.version = b.version)
					""";
		}
		long started = System.nanoTime();
		boolean success = false;
		try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
			statement.setString(1, namespace);
			statement.setString(2, version);
			if (lease != null) {
				statement.setString(3, lease);
			}
			try (var rows = statement.executeQuery()) {
				if (rows.next()) {
					byte[] body = rows.getBytes(1);
					meters.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").increment(body.length);
					success = true;
					return body;
				}
			}
			meters.counter("spring.ai.alibaba.checkpoint.blob.missing", "operation", lease == null ? "read" : "leased_read")
				.increment();
			throw new IllegalStateException("MySQL checkpoint body is missing or its snapshot lease has expired: " + version);
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot read MySQL checkpoint body " + version, ex);
		}
		finally {
			observeBlob("read", started, success);
		}
	}

	WriteStats ensureVersions(Connection connection, Collection<Reference> refs, Map<String, byte[]> bodies)
			throws SQLException {
		long insertedBytes = 0;
		int reused = 0;
		for (var ref : refs.stream().sorted().toList()) {
			requireNamespace(ref);
			byte[] body = bodies.get(ref.version());
			if (body == null) {
				requireVersion(connection, ref.version());
				reused++;
			}
			else {
				insertedBytes += store(connection, ref.version(), body);
			}
		}
		unmark(connection, refs);
		return new WriteStats(insertedBytes, reused);
	}

	private long store(Connection connection, String version, byte[] body) throws SQLException {
		// The existence check reads only the key. A concurrent insert may win if
		// the version was absent, in which case its immutable bytes are retained.
		if (lockVersion(connection, version)) {
			return 0;
		}
		try (var statement = connection.prepareStatement("""
				INSERT INTO GRAPH_CHECKPOINT_BLOB(namespace, version, body, body_bytes) VALUES (?, ?, ?, ?)
				""")) {
			statement.setString(1, namespace);
			statement.setString(2, version);
			statement.setBytes(3, body);
			statement.setLong(4, body.length);
			statement.executeUpdate();
			return body.length;
		}
		catch (SQLException ex) {
			if (ex.getErrorCode() == 1062) {
				return 0;
			}
			throw ex;
		}
	}

	private void requireVersion(Connection connection, String version) throws SQLException {
		if (!lockVersion(connection, version)) {
			meters.counter("spring.ai.alibaba.checkpoint.blob.missing", "operation", "write").increment();
			throw new IllegalStateException("Missing MySQL checkpoint body " + version);
		}
	}

	private boolean lockVersion(Connection connection, String version) throws SQLException {
		try (var statement = connection.prepareStatement("""
				SELECT 1 FROM GRAPH_CHECKPOINT_BLOB WHERE namespace = ? AND version = ? FOR UPDATE
				""")) {
			statement.setString(1, namespace);
			statement.setString(2, version);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	private void unmark(Connection connection, Collection<Reference> refs) throws SQLException {
		try (var statement = connection.prepareStatement("""
				UPDATE GRAPH_CHECKPOINT_BLOB SET orphaned_at = NULL
				WHERE namespace = ? AND version = ? AND orphaned_at IS NOT NULL
				""")) {
			for (var ref : refs.stream().sorted().toList()) {
				statement.setString(1, namespace);
				statement.setString(2, ref.version());
				statement.addBatch();
			}
			statement.executeBatch();
		}
	}

	void requireNamespace(Reference ref) {
		if (!namespace.equals(ref.namespace())) {
			throw new IllegalArgumentException("Checkpoint body belongs to a different MySQL namespace");
		}
	}

	record WriteStats(long insertedBytes, int reused) {
	}

	void observeWrite(long started, int checkpointBytes, long encodedBytes, WriteStats stats) {
		observe("commit", started, stats != null);
		if (stats != null) {
			meters.summary("spring.ai.alibaba.checkpoint.encoded.bytes").record(checkpointBytes);
			meters.summary("spring.ai.alibaba.checkpoint.blob.encoded.bytes").record(encodedBytes);
			meters.counter("spring.ai.alibaba.checkpoint.blob.inserted.bytes").increment(stats.insertedBytes());
			meters.counter("spring.ai.alibaba.checkpoint.blob.reused", "kind", "reference").increment(stats.reused());
		}
	}

	void observe(String operation, long started, boolean success) {
		meters.timer("spring.ai.alibaba.checkpoint." + operation, "backend", "mysql", "result",
				success ? "success" : "failure").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
	}

	private void observeBlob(String operation, long started, boolean success) {
		meters.timer("spring.ai.alibaba.checkpoint.blob." + operation, "result", success ? "success" : "failure")
			.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
	}

	ReadLease openRunLease(boolean resume) {
		var lease = new ReadLease(resume);
		try (var connection = dataSource.getConnection()) {
			MysqlCheckpointSchema.begin(connection);
			lease.create(connection, RUN_LEASE);
			connection.commit();
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot open MySQL checkpoint body lease", ex);
		}
		lease.renewal = Flux.interval(RUN_LEASE.dividedBy(3)).onBackpressureDrop()
			.concatMap(tick -> Mono.fromCallable(() -> lease.renew(RUN_LEASE)).subscribeOn(Schedulers.boundedElastic())
				.onErrorResume(error -> {
					logger.warn("MySQL checkpoint body lease renewal failed", error);
					return Mono.just(true);
				}))
			.takeWhile(Boolean::booleanValue)
			.subscribe();
		return lease;
	}

	ReadLease viewLease(Connection connection) throws SQLException {
		var lease = new ReadLease(false);
		lease.create(connection, snapshotLifetime);
		return lease;
	}

	boolean ownsRunLease(CheckpointStorage.ReadLease lease) {
		return lease instanceof ReadLease mysql && mysql.owner() == this && mysql.renewal != null && !mysql.closed.get();
	}

	final class ReadLease implements CheckpointStorage.ReadLease {

		private final String id = UUID.randomUUID().toString();
		private final boolean resume;
		private final AtomicBoolean closed = new AtomicBoolean();
		private final AtomicLong reads = new AtomicLong();
		private final AtomicLong bytes = new AtomicLong();
		private volatile boolean pinned;
		private Disposable renewal;

		private ReadLease(boolean resume) {
			this.resume = resume;
		}

		private MysqlCheckpointBlobStore owner() {
			return MysqlCheckpointBlobStore.this;
		}

		private void create(Connection connection, Duration lifetime) throws SQLException {
			try (var statement = connection.prepareStatement("""
					INSERT INTO GRAPH_CHECKPOINT_BLOB_LEASE(lease_id, expires_at)
					VALUES (?, TIMESTAMPADD(MICROSECOND, ? * 1000, UTC_TIMESTAMP(6)))
					""")) {
				statement.setString(1, id);
				statement.setLong(2, lifetime.toMillis());
				statement.executeUpdate();
			}
		}

		void pin(Connection connection, Collection<Reference> refs) throws SQLException {
			try (var check = connection.prepareStatement("""
					SELECT 1 FROM GRAPH_CHECKPOINT_BLOB_LEASE
					WHERE lease_id = ? AND expires_at > UTC_TIMESTAMP(6) FOR SHARE
					""")) {
				check.setString(1, id);
				try (var rows = check.executeQuery()) {
					if (!rows.next()) {
						throw new IllegalStateException("MySQL checkpoint body lease has expired");
					}
				}
			}
			unmark(connection, refs);
			try (var statement = connection.prepareStatement("""
					INSERT INTO GRAPH_CHECKPOINT_BLOB_PIN(lease_id, namespace, version) VALUES (?, ?, ?)
					ON DUPLICATE KEY UPDATE lease_id = lease_id
					""")) {
				for (var ref : refs.stream().sorted().toList()) {
					requireNamespace(ref);
					statement.setString(1, id);
					statement.setString(2, namespace);
					statement.setString(3, ref.version());
					statement.addBatch();
				}
				statement.executeBatch();
			}
			pinned |= !refs.isEmpty();
		}

		private boolean renew(Duration lifetime) throws SQLException {
			try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
					UPDATE GRAPH_CHECKPOINT_BLOB_LEASE
					SET expires_at = TIMESTAMPADD(MICROSECOND, ? * 1000, UTC_TIMESTAMP(6))
					WHERE lease_id = ? AND expires_at > UTC_TIMESTAMP(6)
					""")) {
				connection.setAutoCommit(true);
				statement.setLong(1, lifetime.toMillis());
				statement.setString(2, id);
				return statement.executeUpdate() != 0;
			}
		}

		@Override
		public byte[] get(String version) {
			reads.incrementAndGet();
			byte[] body = readBody(version, id);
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
					// Outputs can hold lazy state after the run returns.
					renew(snapshotLifetime);
				}
				else {
					try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(
							"DELETE FROM GRAPH_CHECKPOINT_BLOB_LEASE WHERE lease_id = ?")) {
						connection.setAutoCommit(true);
						statement.setString(1, id);
						statement.executeUpdate();
					}
				}
			}
			catch (SQLException ex) {
				logger.warn("Cannot shorten the MySQL checkpoint body lease", ex);
			}
			if (resume) {
				meters.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").record(reads.get());
				meters.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").record(bytes.get());
			}
		}

	}

	@Override
	public void setDeletionEnabled(boolean enabled) {
		String sql = enabled ? """
				INSERT INTO GRAPH_CHECKPOINT_GC_ENABLED(namespace) VALUES (?)
				ON DUPLICATE KEY UPDATE namespace = namespace
				""" : "DELETE FROM GRAPH_CHECKPOINT_GC_ENABLED WHERE namespace = ?";
		try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
			MysqlCheckpointSchema.begin(connection);
			if (!MysqlCheckpointSchema.lockGuard(connection, true) && enabled) {
				throw new IllegalStateException("Activate managed MySQL checkpoint writes before enabling physical GC");
			}
			statement.setString(1, namespace);
			statement.executeUpdate();
			connection.commit();
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot change MySQL checkpoint body GC mode", ex);
		}
	}

	@Override
	public GcResult collectGarbage(Duration grace, int batchSize) {
		Objects.requireNonNull(grace, "grace");
		if (grace.isNegative() || batchSize <= 0) {
			throw new IllegalArgumentException("Checkpoint GC requires a nonnegative grace period and a positive batch size");
		}
		long started = System.nanoTime();
		boolean success = false;
		try (var connection = dataSource.getConnection()) {
			MysqlCheckpointSchema.begin(connection);
			// The metrics aggregate can scan a namespace. Only the bounded mutations
			// need to exclude publishers and pins.
			var stats = unreferencedStats(connection);
			boolean managedOnly = MysqlCheckpointSchema.lockGuard(connection, true);
			try (var expired = connection.prepareStatement("""
					DELETE FROM GRAPH_CHECKPOINT_BLOB_LEASE WHERE expires_at <= UTC_TIMESTAMP(6)
					ORDER BY expires_at LIMIT ?
					""")) {
				expired.setInt(1, batchSize);
				expired.executeUpdate();
			}
			boolean delete = managedOnly && deletionEnabled(connection);
			var result = sweep(connection, grace, batchSize, stats, delete);
			connection.commit();
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.candidates").record(result.candidates());
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.candidate.bytes").record(result.candidateBytes());
			meters.summary("spring.ai.alibaba.checkpoint.blob.gc.oldest.seconds").record(result.oldestCandidateSeconds());
			meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted").increment(result.deleted());
			meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted.bytes").increment(result.deletedBytes());
			success = true;
			return result;
		}
		catch (SQLException ex) {
			throw new IllegalStateException("Cannot collect MySQL checkpoint bodies", ex);
		}
		finally {
			observeBlob("gc", started, success);
		}
	}

	private boolean deletionEnabled(Connection connection) throws SQLException {
		try (var statement = connection.prepareStatement("SELECT 1 FROM GRAPH_CHECKPOINT_GC_ENABLED WHERE namespace = ?")) {
			statement.setString(1, namespace);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	private GcResult unreferencedStats(Connection connection) throws SQLException {
		try (var statement = connection.prepareStatement("""
				SELECT COUNT(*), COALESCE(SUM(b.body_bytes), 0),
				    COALESCE(TIMESTAMPDIFF(SECOND, MIN(b.orphaned_at), UTC_TIMESTAMP(6)), 0)
				FROM GRAPH_CHECKPOINT_BLOB b WHERE b.namespace = ? AND
				""" + UNREFERENCED)) {
			statement.setString(1, namespace);
			try (var rows = statement.executeQuery()) {
				rows.next();
				return new GcResult(false, rows.getLong(1), rows.getLong(2), rows.getLong(3), 0, 0);
			}
		}
	}

	private GcResult sweep(Connection connection, Duration grace, int batchSize, GcResult stats, boolean deletionEnabled)
			throws SQLException {
		var versions = new ArrayList<Candidate>();
		try (var statement = connection.prepareStatement("""
				SELECT b.version, b.body_bytes, b.orphaned_at IS NOT NULL
				FROM GRAPH_CHECKPOINT_BLOB b WHERE b.namespace = ?
				    AND (b.orphaned_at IS NULL OR
				        (? AND b.orphaned_at <= TIMESTAMPADD(MICROSECOND, -? * 1000, UTC_TIMESTAMP(6))))
				    AND
				""" + UNREFERENCED + " ORDER BY b.orphaned_at IS NULL, b.orphaned_at, b.version LIMIT ?")) {
			statement.setString(1, namespace);
			statement.setBoolean(2, deletionEnabled);
			statement.setLong(3, grace.toMillis());
			statement.setInt(4, batchSize);
			try (var rows = statement.executeQuery()) {
				while (rows.next()) {
					versions.add(new Candidate(rows.getString(1), rows.getLong(2), rows.getBoolean(3)));
				}
			}
		}
		long deleted = 0;
		long deletedBytes = 0;
		try (var remove = connection.prepareStatement(
				"DELETE FROM GRAPH_CHECKPOINT_BLOB WHERE namespace = ? AND version = ?");
				var mark = connection.prepareStatement("""
						UPDATE GRAPH_CHECKPOINT_BLOB SET orphaned_at = UTC_TIMESTAMP(6)
						WHERE namespace = ? AND version = ?
						""")) {
			for (var version : versions) {
				var mutation = version.marked() ? remove : mark;
				bindVersion(mutation, version.version());
				int changed = mutation.executeUpdate();
				if (version.marked()) {
					deleted += changed;
					deletedBytes += changed * version.bytes();
				}
			}
		}
		return new GcResult(deletionEnabled, stats.candidates(), stats.candidateBytes(), stats.oldestCandidateSeconds(), deleted,
				deletedBytes);
	}

	private void bindVersion(PreparedStatement statement, String version) throws SQLException {
		statement.setString(1, namespace);
		statement.setString(2, version);
	}

	private record Candidate(String version, long bytes, boolean marked) {
	}

	public record GcResult(boolean deletionEnabled, long candidates, long candidateBytes, long oldestCandidateSeconds,
			long deleted, long deletedBytes) implements Result {
	}

	@Override
	public Disposable scheduleGarbageCollection(Duration interval, Duration grace, int batchSize) {
		if (interval.toMillis() <= 0 || grace.isNegative() || batchSize <= 0) {
			throw new IllegalArgumentException("Invalid MySQL checkpoint GC schedule");
		}
		return Flux.interval(interval).onBackpressureDrop()
			.concatMap(ignored -> Mono.fromCallable(() -> collectGarbage(grace, batchSize))
				.subscribeOn(Schedulers.boundedElastic())
				.onErrorResume(error -> {
					logger.warn("MySQL checkpoint body collection failed", error);
					return Mono.empty();
				}))
			.subscribe();
	}

}
