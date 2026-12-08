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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** Local filesystem transactions with a single atomically published manifest. */
public final class FileCheckpointDatabase extends LocalCheckpointDatabase {

	private static final Logger logger = LoggerFactory.getLogger(FileCheckpointDatabase.class);

	private static final AtomicBoolean DIRECTORY_SYNC_UNSUPPORTED_LOGGED = new AtomicBoolean();

	private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

	private static final String UUID_PATTERN = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

	private static final Pattern PAYLOAD_NAME = Pattern.compile("record-" + UUID_PATTERN + "[.]bin");

	private static final Pattern TEMP_MANIFEST_NAME = Pattern.compile("manifest-" + UUID_PATTERN + "[.]tmp");

	private static final TypeReference<Map<String, Entry>> ENTRIES = new TypeReference<>() {
	};

	private static final ReentrantLock[] JVM_LOCKS = new ReentrantLock[64];

	static {
		Arrays.setAll(JVM_LOCKS, ignored -> new ReentrantLock());
	}

	private final Path directory;

	private final Path manifest;

	private final ReentrantLock jvmLock;

	private final Consumer<PublishPoint> publicationObserver;

	enum PublishPoint {

		BEFORE_RENAME, AFTER_RENAME

	}

	public FileCheckpointDatabase(Path targetFolder) {
		this(targetFolder, ignored -> {
		});
	}

	FileCheckpointDatabase(Path targetFolder, Consumer<PublishPoint> publicationObserver) {
		this.publicationObserver = publicationObserver;
		try {
			directory = Files.createDirectories(targetFolder.resolve(".managed-checkpoints")).toRealPath();
			manifest = directory.resolve("manifest.json");
			jvmLock = JVM_LOCKS[Math.floorMod(directory.hashCode(), JVM_LOCKS.length)];
			locked(() -> {
				// Make the managed directory and the selected manifest durable before
				// removing files left behind by a process that stopped mid-commit.
				forceDirectory(directory.getParent());
				forceDirectory(directory);
				recover(openManifest());
				return null;
			});
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot open managed checkpoint directory " + targetFolder, ex);
		}
	}

	@Override
	public String label() {
		return "filesystem";
	}

	@Override
	public Object transactionScope() {
		return directory;
	}

	@Override
	public Iterable<String> scan(String prefix) {
		return locked(() -> readManifest().keySet().stream().filter(key -> key.startsWith(prefix)).toList());
	}

	@Override
	<T> T transact(Function<Draft, T> action) {
		return locked(() -> {
			var index = readManifest();
			var draft = new FileDraft(index);
			T result = action.apply(draft);
			if (!draft.changes.isEmpty()) {
				publish(index, draft.changes);
			}
			return result;
		});
	}

	private <T> T locked(IoSupplier<T> action) {
		jvmLock.lock();
		try (var channel = FileChannel.open(directory.resolve("directory.lock"), CREATE, WRITE);
				var lock = channel.lock()) {
			return action.get();
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Managed checkpoint filesystem transaction failed in " + directory, ex);
		}
		finally {
			jvmLock.unlock();
		}
	}

	@FunctionalInterface
	private interface IoSupplier<T> {

		T get() throws IOException;

	}

	private Map<String, Entry> openManifest() throws IOException {
		try {
			return readManifest();
		}
		catch (NoSuchFileException ex) {
			try (var files = Files.list(directory)) {
				if (files.anyMatch(file -> PAYLOAD_NAME.matcher(file.getFileName().toString()).matches())) {
					throw new IOException("Checkpoint manifest is missing while records still exist", ex);
				}
			}
			Path initial = temporaryManifest();
			writeForced(initial, JSON.writeValueAsBytes(Map.of()));
			try {
				Files.move(initial, manifest, ATOMIC_MOVE, REPLACE_EXISTING);
			}
			catch (AtomicMoveNotSupportedException notSupported) {
				Files.move(initial, manifest, REPLACE_EXISTING);
			}
			forceDirectory(directory);
			return Map.of();
		}
	}

	private Map<String, Entry> readManifest() throws IOException {
		try (var input = Files.newInputStream(manifest)) {
			var entries = JSON.readValue(input, ENTRIES);
			if (entries == null || entries.containsValue(null)) {
				throw new IOException("Invalid checkpoint manifest");
			}
			return entries;
		}
	}

	private Path temporaryManifest() {
		return directory.resolve("manifest-" + UUID.randomUUID() + ".tmp");
	}

	private void publish(Map<String, Entry> index, Map<String, Value> changes) throws IOException {
		var superseded = new ArrayList<Path>();
		index.entrySet().removeIf(entry -> expired(entry.getValue().expiresAt()));
		boolean payloadWritten = false;
		for (var change : changes.entrySet()) {
			var previous = index.remove(change.getKey());
			if (previous != null && previous.payload() != null) {
				superseded.add(directory.resolve(previous.payload()));
			}
			var value = change.getValue();
			if (value == null) {
				continue;
			}
			byte[] bytes = value.bytes();
			String key = change.getKey();
			if (key.startsWith(PREFIX + "body:") || key.startsWith(PREFIX + "state:")) {
				String payload = "record-" + UUID.randomUUID() + ".bin";
				writeForced(directory.resolve(payload), bytes);
				index.put(key, new Entry(null, payload, bytes.length, 0));
				payloadWritten = true;
			}
			else {
				index.put(key, new Entry(bytes, null, bytes.length, value.expiresAt()));
			}
		}
		if (payloadWritten) {
			forceDirectory(directory);
		}
		Path temporary = temporaryManifest();
		writeForced(temporary, JSON.writeValueAsBytes(index));
		publicationObserver.accept(PublishPoint.BEFORE_RENAME);
		try {
			Files.move(temporary, manifest, ATOMIC_MOVE, REPLACE_EXISTING);
		}
		catch (AtomicMoveNotSupportedException ex) {
			// Filesystems without atomic rename (FAT32/exFAT, some network shares) still need the
			// manifest replaced; the rename is then not crash-atomic, as in the legacy layout.
			Files.move(temporary, manifest, REPLACE_EXISTING);
		}
		publicationObserver.accept(PublishPoint.AFTER_RENAME);
		forceDirectory(directory);
		superseded.forEach(this::removeObsolete);
	}

	private static void writeForced(Path path, byte[] bytes) throws IOException {
		try (var file = FileChannel.open(path, CREATE_NEW, WRITE)) {
			var buffer = ByteBuffer.wrap(bytes);
			while (buffer.hasRemaining()) {
				file.write(buffer);
			}
			file.force(true);
		}
	}

	/**
	 * Fsyncs the directory so that a rename survives a power loss. Windows refuses to open a
	 * directory as a {@link FileChannel}, so on platforms without an fsync-able directory the fsync
	 * is skipped and only the file fsync plus the rename protect the manifest. A power loss inside
	 * that window can lose the manifest entry while payload files survive; {@link #openManifest()}
	 * then fails loudly instead of silently dropping checkpoints. An access denial on a POSIX
	 * platform is a real permission problem and is propagated.
	 */
	private static void forceDirectory(Path path) throws IOException {
		try (var dir = FileChannel.open(path, READ)) {
			dir.force(true);
		}
		catch (AccessDeniedException ex) {
			if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
				throw ex;
			}
			if (DIRECTORY_SYNC_UNSUPPORTED_LOGGED.compareAndSet(false, true)) {
				logger.warn(
						"Directory fsync is unsupported on this platform; checkpoint commits rely on file fsync and atomic rename only",
						ex);
			}
		}
	}

	private void recover(Map<String, Entry> index) throws IOException {
		Set<String> live = new HashSet<>();
		index.values().forEach(entry -> {
			if (entry.payload() != null) {
				live.add(entry.payload());
			}
		});
		try (var files = Files.newDirectoryStream(directory)) {
			for (var file : files) {
				String name = file.getFileName().toString();
				if ((PAYLOAD_NAME.matcher(name).matches() || TEMP_MANIFEST_NAME.matcher(name).matches())
						&& !live.contains(name)) {
					removeObsolete(file);
				}
			}
		}
	}

	private void removeObsolete(Path file) {
		try {
			Files.deleteIfExists(file);
		}
		catch (IOException ex) {
			logger.warn("Could not remove obsolete checkpoint file {}", file, ex);
		}
	}

	private record Entry(byte[] inline, String payload, int length, long expiresAt) {

		Entry {
			if (length <= 0 || (inline == null) == (payload == null) || inline != null && inline.length != length
					|| payload != null && !PAYLOAD_NAME.matcher(payload).matches()) {
				throw new IllegalArgumentException("Invalid checkpoint manifest entry");
			}
		}

	}

	private final class FileDraft extends Draft {

		private final Map<String, Entry> index;

		FileDraft(Map<String, Entry> index) {
			this.index = index;
		}

		private Entry live(String key) {
			var entry = index.get(key);
			return entry == null || expired(entry.expiresAt()) ? null : entry;
		}

		@Override
		byte[] stored(String key) {
			var entry = live(key);
			if (entry == null || entry.payload() == null) {
				return entry == null ? null : entry.inline();
			}
			try {
				byte[] bytes = Files.readAllBytes(directory.resolve(entry.payload()));
				if (bytes.length != entry.length()) {
					throw new IOException("Unexpected checkpoint record length: " + entry.payload());
				}
				return bytes;
			}
			catch (IOException ex) {
				throw new UncheckedIOException("Cannot read managed checkpoint record", ex);
			}
		}

		@Override
		long storedLength(String key) {
			var entry = live(key);
			if (entry == null) {
				return 0;
			}
			if (entry.payload() == null) {
				return entry.length();
			}
			try {
				return Files.size(directory.resolve(entry.payload()));
			}
			catch (IOException ex) {
				throw new UncheckedIOException("Cannot stat managed checkpoint record", ex);
			}
		}

	}

}
