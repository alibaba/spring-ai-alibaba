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
package com.alibaba.cloud.ai.graph.checkpoint.savers.file;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.LocalCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.LocalCheckpointSupport;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointCutover;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.FileCheckpointDatabase;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.KeyValueCheckpointStorage.LegacyThread;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.alibaba.cloud.ai.graph.serializer.check_point.CheckPointSerializer;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import io.micrometer.core.instrument.MeterRegistry;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.component;
import static java.lang.String.format;

/**
 * A CheckpointSaver that stores Checkpoints in the filesystem.
 * <p>
 * Empty directories on POSIX and the default Windows filesystem use managed checkpoints
 * by default. These require atomic manifest replacement. On Windows the JDK cannot sync
 * directory entries, so the latest rename may be lost after a power failure.
 * </p>
 * <p>
 * In legacy mode each RunnableConfig is associated with a file in the targetFolder. The file is
 * named "thread-<i>threadId</i>.saver" if the RunnableConfig has a threadId, or
 * "thread-$default.saver" if it doesn't.
 * </p>
 * <p>
 * Full checkpoint history is loaded from the file on demand. In memory this saver keeps
 * only a bounded latest-checkpoint cache.
 * </p>
 */
public class FileSystemSaver implements ManagedCheckpointSaver {

	public static final String EXTENSION = ".saver";
	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(FileSystemSaver.class);
	private static final Set<Path> EXECUTION_LOCK_PATHS = ConcurrentHashMap.newKeySet();
	private static final ReentrantLock[] LEGACY_WRITE_LOCKS = IntStream.range(0, 64)
			.mapToObj(i -> new ReentrantLock())
			.toArray(ReentrantLock[]::new);
	private static final int MAX_CUTOVER_BATCH_FILES = 64;

	private static final long MAX_CUTOVER_BATCH_BYTES = 8 * 1024 * 1024;

	private static final String UNSAFE_THREAD_ID_MESSAGE = "threadId contains an unsafe path segment: ";

	private final Path targetFolder;

	private final LocalCheckpointSupport managed;
	private final FileCheckpointDatabase bridgeDatabase;
	private final String legacySnapshot;

	private final CheckPointSerializer serializer;

	private final Map<String, Checkpoint> latestCheckpointCache;
	private final ReentrantLock lock = new ReentrantLock();
	private final int maxCachedThreads;

	/**
	 * Protected constructor for FileSystemSaver. Use {@link #builder()} to create
	 * instances.
	 * @param targetFolder the directory where checkpoint files are stored
	 * @param stateSerializer the serializer used to persist checkpoint state
	 */
	protected FileSystemSaver(Path targetFolder, StateSerializer stateSerializer) {
		this(new Builder()
				.targetFolder(targetFolder)
				.stateSerializer(stateSerializer));
	}

	@SuppressWarnings("unchecked")
	protected FileSystemSaver(Builder builder) {
		StateSerializer stateSerializer = builder.stateSerializer == null ? StateGraph.DEFAULT_JACKSON_SERIALIZER
				: builder.stateSerializer;
		this.serializer = new CheckPointSerializer(stateSerializer);
		this.targetFolder = Objects.requireNonNull(builder.targetFolder, "targetFolder cannot be null");
		this.maxCachedThreads = builder.maxCachedThreads;
		this.latestCheckpointCache = createLatestCheckpointCache(builder.maxCachedThreads);

		try {
			if (Files.exists(this.targetFolder) && !Files.isDirectory(this.targetFolder)) {
				throw new IllegalArgumentException(format("targetFolder '%s' must be a directory", this.targetFolder));
			}
			Files.createDirectories(this.targetFolder);
		}
		catch (IOException ex) {
			throw new IllegalArgumentException(format("targetFolder '%s' cannot be created", this.targetFolder), ex);
		}
		boolean hasManagedDirectory = Files.isDirectory(targetFolder.resolve(".managed-checkpoints"));
		var fileSystem = targetFolder.getFileSystem();
		boolean canUseDirectory = fileSystem.supportedFileAttributeViews().contains("posix")
				|| (File.separatorChar == '\\' && fileSystem == FileSystems.getDefault());
		this.bridgeDatabase = hasManagedDirectory || canUseDirectory && !Boolean.FALSE.equals(builder.managedCheckpoints)
				|| Boolean.TRUE.equals(builder.managedCheckpoints) ? new FileCheckpointDatabase(targetFolder) : null;
		String mode = bridgeDatabase == null ? null : CheckpointCutover.mode(bridgeDatabase);
		String snapshot = CheckpointCutover.snapshot(mode);
		if (mode == null && bridgeDatabase != null) {
			if (Boolean.FALSE.equals(builder.managedCheckpoints) || hasLegacyHistory()) {
				CheckpointCutover.rememberCompatibility(bridgeDatabase);
				snapshot = CheckpointCutover.snapshot(CheckpointCutover.mode(bridgeDatabase));
			}
			else {
				snapshot = CheckpointCutover.activate(bridgeDatabase, this::freezeLegacyHistory);
			}
		}
		this.legacySnapshot = snapshot;
		this.managed = snapshot == null ? null
				: new LocalCheckpointSupport(this, bridgeDatabase, stateSerializer, this::legacyThread);
	}

	/**
	 * Creates a new builder for FileSystemSaver.
	 * @return a new Builder instance
	 */
	public static Builder builder() {
		return new Builder();
	}

	@Override
	public boolean managedCheckpointsEnabled() {
		return managed != null;
	}

	@Override
	public CheckpointStorage checkpointStorage(CheckpointBlobStore blobStore) {
		return requireManaged().storage(blobStore);
	}

	/** Creates a body store that participates in this saver's transactions. */
	public LocalCheckpointBlobStore checkpointBlobStore(String namespace) {
		return requireManaged().blobStore(namespace);
	}

	/** Creates a body store with a custom registry and snapshot lease duration. */
	public LocalCheckpointBlobStore checkpointBlobStore(String namespace, MeterRegistry registry,
			Duration snapshotLifetime) {
		return requireManaged().blobStore(namespace, registry, snapshotLifetime);
	}

	/**
	 * Removes expired archives that are no longer reachable from retained parent
	 * checkpoints.
	 */
	public int pruneArchivedThreads(Duration retention, int batchSize) {
		return requireManaged().storage(null).pruneArchivedThreads(retention, batchSize);
	}

	private LocalCheckpointSupport requireManaged() {
		if (managed == null) {
			throw new IllegalStateException("Activate managed checkpoints in storage, then recreate the saver");
		}
		return managed;
	}

	@Override
	public Object executionScope() {
		return managed == null ? targetFolder.toAbsolutePath().normalize() : managed.executionScope();
	}

	@Override
	public ExecutionLease acquireExecutionLease(RunnableConfig config) throws IOException {
		if (managed != null) {
			return managed.acquireExecutionLease(config);
		}
		requireCurrentCompatibilityMode();
		Path checkpointPath = getPath(config).toAbsolutePath();
		Path lockPath = checkpointPath.getParent().toRealPath().resolve(checkpointPath.getFileName() + ".lock");
		String threadId = getThreadId(config);
		if (!EXECUTION_LOCK_PATHS.add(lockPath)) {
			throw busyThread(threadId, null);
		}
		FileChannel channel = null;
		try {
			channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
			if (channel.tryLock() == null) {
				throw busyThread(threadId, null);
			}
			lock.lock();
			try {
				removeCachedLatest(threadId);
			}
			finally {
				lock.unlock();
			}
			var acquiredChannel = channel;
			return () -> {
				try {
					acquiredChannel.close();
				}
				catch (IOException ex) {
					throw new UncheckedIOException(ex);
				}
				finally {
					EXECUTION_LOCK_PATHS.remove(lockPath);
				}
			};
		}
		catch (RuntimeException | IOException | Error failure) {
			try {
				if (channel != null) {
					channel.close();
				}
			}
			catch (IOException closeFailure) {
				failure.addSuppressed(closeFailure);
			}
			finally {
				EXECUTION_LOCK_PATHS.remove(lockPath);
			}
			if (failure instanceof OverlappingFileLockException) {
				throw busyThread(threadId, failure);
			}
			throw failure;
		}
	}

	private static IllegalStateException busyThread(String threadId, Throwable cause) {
		return new IllegalStateException("A durable graph execution is already active for thread '" + threadId + "'", cause);
	}

	private String getBaseName(RunnableConfig config) {
		var threadId = config.threadId().orElse(THREAD_ID_DEFAULT);
		return format("thread-%s", threadId);
	}

	/**
	 * Resolves the legacy checkpoint file inside the target folder.
	 * <p>
	 * The thread id becomes part of the file name, so a thread id carrying a path
	 * separator would let the checkpoint escape the target folder. Both separators are
	 * rejected explicitly, because a backslash is a valid file name character on POSIX
	 * systems and would otherwise only be rejected on Windows.
	 * </p>
	 */
	private Path getPath(RunnableConfig config) {
		String threadId = getThreadId(config);
		if (threadId.indexOf('/') >= 0 || threadId.indexOf('\\') >= 0) {
			throw new IllegalArgumentException(UNSAFE_THREAD_ID_MESSAGE + threadId);
		}
		return targetFolder.toAbsolutePath().resolve(getBaseName(config).concat(EXTENSION));
	}

	private File getFile(RunnableConfig config) {
		return getPath(config).toFile();
	}

	private String getThreadId(RunnableConfig config) {
		return config.threadId().orElse(THREAD_ID_DEFAULT);
	}

	private void serialize(LinkedList<Checkpoint> checkpoints, File outFile) throws IOException {
		Objects.requireNonNull(checkpoints, "checkpoints cannot be null");
		Objects.requireNonNull(outFile, "outFile cannot be null");
		Path destination = outFile.toPath().toAbsolutePath();
		Path temporary = Files.createTempFile(destination.getParent(), ".checkpoint-", ".tmp");
		try {
			try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(temporary))) {
				out.writeInt(checkpoints.size());
				for (Checkpoint checkpoint : checkpoints) {
					serializer.writeBare(checkpoint, out);
				}
			}
			try {
				Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			}
			catch (AtomicMoveNotSupportedException ex) {
				Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
			}
		}
		finally {
			Files.deleteIfExists(temporary);
		}
	}

	private void deserialize(File file, LinkedList<Checkpoint> result) throws IOException, ClassNotFoundException {
		Objects.requireNonNull(file, "file cannot be null");
		Objects.requireNonNull(result, "result cannot be null");

		try (ObjectInputStream ois = new ObjectInputStream(Files.newInputStream(file.toPath()))) {
			int size = ois.readInt();
			for (int i = 0; i < size; i++) {
				result.add(serializer.read(ois));
			}
		}
	}

	private LinkedList<Checkpoint> deserialize(File file) throws IOException, ClassNotFoundException {
		LinkedList<Checkpoint> checkpoints = new LinkedList<>();
		if (file.exists()) {
			deserialize(file, checkpoints);
		}
		return checkpoints;
	}

	private Optional<Checkpoint> deserializeLatest(File file) throws IOException, ClassNotFoundException {
		if (!file.exists()) {
			return Optional.empty();
		}

		try (ObjectInputStream ois = new ObjectInputStream(Files.newInputStream(file.toPath()))) {
			int size = ois.readInt();
			if (size == 0) {
				return Optional.empty();
			}
			return Optional.of(serializer.read(ois));
		}
	}

	private Optional<Checkpoint> deserializeCheckpoint(File file, String checkpointId)
			throws IOException, ClassNotFoundException {
		if (!file.exists()) {
			return Optional.empty();
		}

		try (ObjectInputStream ois = new ObjectInputStream(Files.newInputStream(file.toPath()))) {
			int size = ois.readInt();
			for (int i = 0; i < size; i++) {
				Checkpoint checkpoint = serializer.read(ois);
				if (checkpoint.getId().equals(checkpointId)) {
					return Optional.of(checkpoint);
				}
			}
			return Optional.empty();
		}
	}

	/** Drain old executions, publish the legacy snapshot, then recreate the saver. */
	public void activateManagedCheckpointWrites() {
		var database = bridgeDatabase == null ? new FileCheckpointDatabase(targetFolder) : bridgeDatabase;
		CheckpointCutover.activate(database, snapshot -> freezeLegacyHistory(database, snapshot));
	}

	private boolean hasLegacyHistory() {
		try (var files = Files.list(targetFolder)) {
			return files.anyMatch(FileSystemSaver::isReleasedCheckpointFile);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot inspect the legacy checkpoint directory", ex);
		}
	}

	private static boolean isReleasedCheckpointFile(Path path) {
		String name = path.getFileName().toString();
		return Files.isRegularFile(path) && name.startsWith("thread-") && name.endsWith(EXTENSION);
	}

	private void freezeLegacyHistory(String snapshot) {
		freezeLegacyHistory(bridgeDatabase, snapshot);
	}

	private void freezeLegacyHistory(FileCheckpointDatabase database, String snapshot) {
		try (var files = Files.list(targetFolder)) {
			var histories = files.filter(FileSystemSaver::isReleasedCheckpointFile).toList();
			var batch = new LinkedHashMap<String, byte[]>();
			long batchBytes = 0;
			for (var history : histories) {
				String name = history.getFileName().toString();
				String thread = name.substring("thread-".length(), name.length() - EXTENSION.length());
				byte[] data = Files.readAllBytes(history);
				if (!batch.isEmpty() && batchBytes + data.length > MAX_CUTOVER_BATCH_BYTES) {
					writeLegacyBatch(database, batch);
					batchBytes = 0;
				}
				batch.put(CheckpointCutover.historyKey(snapshot, thread), data);
				batchBytes += data.length;
				if (batch.size() == MAX_CUTOVER_BATCH_FILES || batchBytes >= MAX_CUTOVER_BATCH_BYTES) {
					writeLegacyBatch(database, batch);
					batchBytes = 0;
				}
			}
			if (!batch.isEmpty()) {
				writeLegacyBatch(database, batch);
			}
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot freeze the legacy checkpoint directory", ex);
		}
	}

	private static void writeLegacyBatch(FileCheckpointDatabase database, Map<String, byte[]> batch) {
		database.transaction(tx -> {
			batch.forEach(tx::put);
			return null;
		});
		batch.clear();
	}

	private void requireCurrentCompatibilityMode() {
		if (Files.isDirectory(targetFolder.resolve(".managed-checkpoints"))) {
			var database = bridgeDatabase == null ? new FileCheckpointDatabase(targetFolder) : bridgeDatabase;
			if (CheckpointCutover.snapshot(CheckpointCutover.mode(database)) != null) {
				throw new IllegalStateException("Checkpoint storage is now managed. Recreate the saver after cutover.");
			}
		}
	}

	private LegacyThread legacyThread(CheckpointKeyValueDatabase.Txn tx, String thread) {
		byte[] payload = tx.get(CheckpointCutover.historyKey(legacySnapshot, thread));
		if (payload == null) {
			return null;
		}
		try (var stream = new ObjectInputStream(new ByteArrayInputStream(payload))) {
			int count = stream.readInt();
			var checkpoints = new LinkedList<Checkpoint>();
			for (int i = 0; i < count; i++) {
				checkpoints.add(serializer.read(stream));
			}
			return checkpoints.isEmpty() ? null
					: new LegacyThread("file-legacy-" + component(thread), false, List.copyOf(checkpoints));
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot read published file checkpoint history", ex);
		}
		catch (ClassNotFoundException ex) {
			throw new IllegalStateException("Cannot read published file checkpoint history", ex);
		}
	}

	private LinkedList<Checkpoint> loadCheckpoints(RunnableConfig config) throws IOException, ClassNotFoundException {
		return deserialize(getFile(config));
	}

	private void insertCheckpoint(RunnableConfig config, Checkpoint checkpoint) throws Exception {
		LinkedList<Checkpoint> checkpoints = loadCheckpoints(config);
		checkpoints.push(checkpoint);
		retainLatestCheckpoints(checkpoints, config);
		File targetFile = getFile(config);
		serialize(checkpoints, targetFile);
	}

	private void updateCheckpoint(RunnableConfig config, String checkpointId, Checkpoint checkpoint) throws Exception {
		LinkedList<Checkpoint> checkpoints = loadCheckpoints(config);
		int index = IntStream.range(0, checkpoints.size())
				.filter(i -> checkpoints.get(i).getId().equals(checkpointId))
				.findFirst()
				.orElseThrow(() -> new NoSuchElementException(format("Checkpoint with id %s not found!", checkpointId)));
		checkpoints.set(index, checkpoint);
		retainLatestCheckpoints(checkpoints, config);
		serialize(checkpoints, getFile(config));
	}

	/**
	 * Lists active checkpoints for the configured thread.
	 */
	@Override
	public Collection<Checkpoint> list(RunnableConfig config) {
		if (managed != null) {
			return managed.storage(null).readHistory(config);
		}
		requireCurrentCompatibilityMode();
		lock.lock();
		try {
			LinkedList<Checkpoint> checkpoints = loadCheckpoints(config);
			String threadId = getThreadId(config);
			if (checkpoints.isEmpty()) {
				removeCachedLatest(threadId);
			}
			else {
				cacheLatest(threadId, checkpoints.peek());
			}
			return Collections.unmodifiableCollection(checkpoints);
		}
		catch (InvalidPathException ex) {
			// InvalidPathException is an IllegalArgumentException; keep the legacy wrapping for invalid file names.
			throw new RuntimeException(ex);
		}
		catch (IllegalArgumentException ex) {
			throw ex;
		}
		catch (Exception ex) {
			throw new RuntimeException(ex);
		}
		finally {
			lock.unlock();
		}
	}

	/**
	 * Gets a checkpoint for the configured thread.
	 */
	@Override
	public Optional<Checkpoint> get(RunnableConfig config) {
		if (managed != null) {
			return managed.storage(null).readCheckpoint(config, null);
		}
		requireCurrentCompatibilityMode();
		lock.lock();
		try {
			String threadId = getThreadId(config);
			File targetFile = getFile(config);
			if (config.checkPointId().isPresent()) {
				return deserializeCheckpoint(targetFile, config.checkPointId().get());
			}

			Optional<Checkpoint> cached = getCachedLatest(threadId);
			if (cached.isPresent()) {
				return cached;
			}

			Optional<Checkpoint> latest = deserializeLatest(targetFile);
			latest.ifPresent(checkpoint -> cacheLatest(threadId, checkpoint));
			return latest;
		}
		catch (InvalidPathException ex) {
			// InvalidPathException is an IllegalArgumentException; keep the legacy wrapping for invalid file names.
			throw new RuntimeException(ex);
		}
		catch (IllegalArgumentException ex) {
			throw ex;
		}
		catch (Exception ex) {
			throw new RuntimeException(ex);
		}
		finally {
			lock.unlock();
		}
	}

	@FunctionalInterface
	private interface LegacyWriteLock extends AutoCloseable {
		@Override
		void close();
	}

	private LegacyWriteLock acquireLegacyWriteLock(RunnableConfig config) throws IOException {
		lock.lock();
		ReentrantLock stripeLock = null;
		FileChannel channel = null;
		FileLock fileLock = null;
		try {
			// Resolve symlinks before ".." so the lock and the checkpoint share a parent.
			Path checkpointPath = getPath(config).toAbsolutePath();
			// Replace the extension so a valid checkpoint filename always leaves room for its lock.
			String name = checkpointPath.getFileName().toString();
			String lockName = name.substring(0, name.length() - EXTENSION.length()) + ".wlock";
			Path lockPath = checkpointPath.getParent().toRealPath().resolve(lockName);
			stripeLock = LEGACY_WRITE_LOCKS[Math.floorMod(lockPath.hashCode(), LEGACY_WRITE_LOCKS.length)];
			stripeLock.lock();
			channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
			fileLock = channel.lock();
			final ReentrantLock acquiredStripeLock = stripeLock;
			final FileChannel acquiredChannel = channel;
			final FileLock acquiredFileLock = fileLock;
			return () -> {
				try {
					try {
						acquiredFileLock.release();
					}
					finally {
						acquiredChannel.close();
					}
				}
				catch (IOException ex) {
					throw new UncheckedIOException(ex);
				}
				finally {
					acquiredStripeLock.unlock();
					lock.unlock();
				}
			};
		}
		catch (IOException | RuntimeException | Error failure) {
			if (fileLock != null) {
				try {
					fileLock.release();
				}
				catch (IOException closeFailure) {
					failure.addSuppressed(closeFailure);
				}
			}
			if (channel != null) {
				try {
					channel.close();
				}
				catch (IOException closeFailure) {
					failure.addSuppressed(closeFailure);
				}
			}
			if (stripeLock != null) {
				stripeLock.unlock();
			}
			lock.unlock();
			throw failure;
		}
	}

	/**
	 * Inserts or updates a checkpoint.
	 */
	@Override
	public RunnableConfig put(RunnableConfig config, Checkpoint checkpoint) throws Exception {
		if (managed != null) {
			return managed.storage(null).commitDirect(config, checkpoint);
		}
		requireCurrentCompatibilityMode();
		try (LegacyWriteLock ignored = acquireLegacyWriteLock(config)) {
			String threadId = getThreadId(config);
			if (config.checkPointId().isPresent()) {
				String checkpointId = config.checkPointId().get();
				updateCheckpoint(config, checkpointId, checkpoint);
				getCachedLatest(threadId)
						.filter(latest -> latest.getId().equals(checkpointId))
						.ifPresent(latest -> cacheLatest(threadId, checkpoint));
				return config;
			}

			insertCheckpoint(config, checkpoint);
			cacheLatest(threadId, checkpoint);
			return RunnableConfig.builder(config)
					.checkPointId(checkpoint.getId())
					.build();
		}
	}

	@Override
	public RunnableConfig putIfLatest(RunnableConfig config, String expectedCheckpointId, Checkpoint checkpoint)
			throws Exception {
		if (managed != null) {
			return managed.storage(null).commitDirectIfLatest(config, expectedCheckpointId, checkpoint);
		}
		requireCurrentCompatibilityMode();
		try (LegacyWriteLock ignored = acquireLegacyWriteLock(config)) {
			LinkedList<Checkpoint> checkpoints = loadCheckpoints(config);
			Checkpoint latest = checkpoints.peek();
			String actualLatest = latest == null ? null : latest.getId();
			if (!Objects.equals(expectedCheckpointId, actualLatest)) {
				throw new IllegalStateException("checkpoint append rejected: expected latest '" + expectedCheckpointId
						+ "' but current latest is '" + actualLatest + "'");
			}
			checkpoints.push(checkpoint);
			retainLatestCheckpoints(checkpoints, config);
			serialize(checkpoints, getFile(config));
			cacheLatest(getThreadId(config), checkpoint);
			return RunnableConfig.builder(config).checkPointId(checkpoint.getId()).build();
		}
	}

	/**
	 * Releases the active thread and returns the released checkpoints.
	 */
	@Override
	public Tag release(RunnableConfig config) throws Exception {
		if (managed != null) {
			return managed.storage(null).release(config);
		}
		requireCurrentCompatibilityMode();
		try (LegacyWriteLock ignored = acquireLegacyWriteLock(config)) {
			String threadId = getThreadId(config);
			LinkedList<Checkpoint> checkpoints = loadCheckpoints(config);
			releaseFile(config);
			removeCachedLatest(threadId);
			return new Tag(threadId, checkpoints);
		}
	}

	/**
	 * Releases the checkpoints associated with the given configuration. This involves
	 * copying the current checkpoint file (e.g., "thread-123.saver") to a versioned
	 * backup file (e.g., "thread-123-v1.saver", "thread-123-v2.saver", etc.) based on
	 * existing versioned files, deleting the original unversioned file, and then clearing
	 * the in-memory checkpoints.
	 * @param config The configuration for which to release checkpoints.
	 * @throws Exception If an error occurs during file operations or releasing from
	 * memory.
	 */
	private void releaseFile(RunnableConfig config) throws Exception {
		var currentPath = getPath(config);
		var folder = currentPath.getParent();

		if (!Files.exists(currentPath)) {
			log.warn("file {} doesn't exist. Skipping file operations.", currentPath);
			return;
		}

		var versionPattern = Pattern.compile(Pattern.quote(getBaseName(config)) + "-v(\\d+)" + Pattern.quote(EXTENSION) + "$");

		int maxVersion = 0;
		try (var stream = Files.list(folder)) {
			maxVersion = stream.map(path -> path.getFileName().toString())
				.map(versionPattern::matcher)
				.filter(Matcher::matches)
				.mapToInt(matcher -> Integer.parseInt(matcher.group(1)))
				.max()
				.orElse(0); // Default to 0 if no versioned files found
		}
		catch (IOException e) {
			log.error(
					"Failed to list directory {} to determine next version number for backup. Skipping file operations.",
					targetFolder, e);
			return;
		}

		int nextVersion = maxVersion + 1;
		var backupFilename = format("%s-v%d%s", getBaseName(config), nextVersion, EXTENSION);
		Path backupPath = folder.resolve(backupFilename);

		Files.copy(currentPath, backupPath, StandardCopyOption.REPLACE_EXISTING);

		Files.delete(currentPath);

	}

	/**
	 * Delete the checkpoint file associated with the given RunnableConfig.
	 * @param config the RunnableConfig for which the checkpoint file should be cleared
	 * @return true if the file existed and was successfully deleted, false otherwise
	 */
	public boolean deleteFile(RunnableConfig config) {
		if (managed != null) {
			throw new UnsupportedOperationException("Use archive pruning and checkpoint blob GC in managed mode");
		}
		requireCurrentCompatibilityMode();
		Path path = getPath(config);
		try (LegacyWriteLock ignored = acquireLegacyWriteLock(config)) {
			boolean deleted = Files.deleteIfExists(path);
			removeCachedLatest(getThreadId(config));
			return deleted;
		}
		catch (IOException | UncheckedIOException e) {
			log.warn("Failed to delete checkpoint file {}", path, e);
			return false;
		}
	}

	/**
	 * Creates a bounded LRU cache for latest checkpoints.
	 */
	private static Map<String, Checkpoint> createLatestCheckpointCache(int maxCachedThreads) {
		if (maxCachedThreads == 0) {
			return Collections.emptyMap();
		}
		return new LinkedHashMap<>(16, 0.75f, true) {
			@Override
			protected boolean removeEldestEntry(Map.Entry<String, Checkpoint> eldest) {
				return size() > maxCachedThreads;
			}
		};
	}

	private Optional<Checkpoint> getCachedLatest(String threadId) {
		if (maxCachedThreads == 0) {
			return Optional.empty();
		}
		return Optional.ofNullable(latestCheckpointCache.get(threadId));
	}

	private void cacheLatest(String threadId, Checkpoint checkpoint) {
		if (maxCachedThreads > 0) {
			latestCheckpointCache.put(threadId, checkpoint);
		}
	}

	private void removeCachedLatest(String threadId) {
		if (maxCachedThreads > 0) {
			latestCheckpointCache.remove(threadId);
		}
	}

	/**
	 * Builder class for FileSystemSaver.
	 */
	public static class Builder {
		private Path targetFolder;
		private StateSerializer stateSerializer;
		private int maxCachedThreads = 1024;

		private Boolean managedCheckpoints;

		/** Selects the mode for a new directory. Existing data follows the stored mode. */
		public Builder managedCheckpoints(boolean enabled) {
			this.managedCheckpoints = enabled;
			return this;
		}

		public Builder targetFolder(Path targetFolder) {
			this.targetFolder = targetFolder;
			return this;
		}

		public Builder stateSerializer(StateSerializer stateSerializer) {
			this.stateSerializer = stateSerializer;
			return this;
		}

		/**
		 * Sets the maximum number of latest checkpoints retained in memory.
		 * @param maxCachedThreads max cached threads, or 0 to disable the cache
		 * @return this builder
		 */
		public Builder maxCachedThreads(int maxCachedThreads) {
			if (maxCachedThreads < 0) {
				throw new IllegalArgumentException("maxCachedThreads must be greater than or equal to 0");
			}
			this.maxCachedThreads = maxCachedThreads;
			return this;
		}

		/**
		 * Builds a new FileSystemSaver instance.
		 * @return a new FileSystemSaver instance
		 * @throws IllegalArgumentException if targetFolder is null
		 */
		public FileSystemSaver build() {
			return new FileSystemSaver(this);
		}
	}

}
