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
package com.alibaba.cloud.ai.graph.agent.tools;

import com.alibaba.cloud.ai.graph.RunnableConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Manages shell sessions and command execution.
 * Provides persistent shell execution capabilities with state preservation.
 *
 * <p>This class maintains a global registry of shell sessions keyed by {@code threadId},
 * enabling session recovery after Human-in-the-Loop (HITL) interrupts. When a graph
 * resumes with a fresh {@link RunnableConfig} (which has an empty context), the session
 * can be looked up from the registry using the same threadId, preserving working directory,
 * environment variables, and other shell state.</p>
 */
public class ShellSessionManager {

	private static final Logger log = LoggerFactory.getLogger(ShellSessionManager.class);
	private static final String DONE_MARKER_PREFIX = "__LC_SHELL_DONE__";
	private static final String SESSION_INSTANCE_CONTEXT_KEY = "_SHELL_SESSION_";
	private static final String SESSION_PATH_CONTEXT_KEY = "_SHELL_PATH_";

	/**
	 * Context key of the flag that {@link #prepareForRelease} adds to the config of a run
	 * and {@link #releaseSession(RunnableConfig)} sets. The configs handed to the tool
	 * calls of the run are copies of that config and share the flag, so the record that a
	 * thread was released lives exactly as long as the run's configs: nothing is kept
	 * for the many threads that are released and gone.
	 */
	private static final String SESSION_RELEASED_CONTEXT_KEY = "_SHELL_RELEASED_";

	/**
	 * Global registry of shell sessions, keyed by threadId.
	 * This enables session recovery after HITL interrupts where the original
	 * RunnableConfig.context is lost but the threadId is preserved.
	 */
	private static final ConcurrentHashMap<String, SessionEntry> SESSION_REGISTRY = new ConcurrentHashMap<>();

	/**
	 * One lock per threadId, held while {@link #executeCommand} starts a session for the
	 * thread on first use, so that parallel tool calls of one thread start one session.
	 */
	private static final ConcurrentHashMap<String, Object> SESSION_START_LOCKS = new ConcurrentHashMap<>();

	/**
	 * Entry in the session registry, holding the session, its workspace path and the
	 * manager that started it (which knows how to shut it down).
	 */
	private record SessionEntry(ShellSession session, Path workspacePath, ShellSessionManager owner) {
	}

	private final Path workspaceRoot;
	private final boolean useTemporaryWorkspace;
	private final List<String> startupCommands;
	private final List<String> shutdownCommands;
	private final long commandTimeout;
	private final long startupTimeout;
	private final long terminationTimeout;
	private final int maxOutputLines;
	private final Long maxOutputBytes;
	private final List<String> shellCommand;
	private final Map<String, String> environment;
	private final List<RedactionRule> redactionRules;

	private ShellSessionManager(Builder builder) {
		this.workspaceRoot = builder.workspaceRoot;
		this.useTemporaryWorkspace = builder.workspaceRoot == null;
		this.startupCommands = new ArrayList<>(builder.startupCommands);
		this.shutdownCommands = new ArrayList<>(builder.shutdownCommands);
		this.commandTimeout = builder.commandTimeout;
		this.startupTimeout = builder.startupTimeout;
		this.terminationTimeout = builder.terminationTimeout;
		this.maxOutputLines = builder.maxOutputLines;
		this.maxOutputBytes = builder.maxOutputBytes;
		this.shellCommand = new ArrayList<>(builder.shellCommand);
		this.environment = new HashMap<>(builder.environment);
		this.redactionRules = new ArrayList<>(builder.redactionRules);
	}

	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Initialize shell session.
	 * The session is registered in the global registry using {@code threadId} as the key,
	 * enabling recovery after HITL interrupts.
	 */
	public void initialize(RunnableConfig config) {
		try {
			Path workspace = workspaceRoot;
			if (useTemporaryWorkspace) {
				Path tempDir = Files.createTempDirectory("shell_tool_");
				config.context().put(SESSION_PATH_CONTEXT_KEY, tempDir);

				workspace = tempDir;
			} else {
				Files.createDirectories(workspace);
			}

			ShellSession session = new ShellSession(workspace, shellCommand, environment, terminationTimeout);
			session.start();
			log.info("Started shell session in workspace: {}", workspace);

			// Run startup commands before the session is published in the context and the
			// registry, so that no other tool call of the thread runs a command before them.
			try {
				for (String command : startupCommands) {
					CommandResult result = session.execute(command, startupTimeout, maxOutputLines, maxOutputBytes);
					if (result.isTimedOut() || (result.getExitCode() != null && result.getExitCode() != 0)) {
						throw new RuntimeException("Startup command failed: " + command + ", exit code: " + result.getExitCode());
					}
				}
			} catch (RuntimeException e) {
				// The session is not published, so cleanup(config) cannot find it: run the
				// shutdown commands here, as cleanup would, to undo what the startup did.
				runShutdownCommands(session);
				// Neither can a release, so what the startup left running is stopped here.
				session.stopDescendantsOnClose = true;
				session.close();
				throw e;
			}

			config.context().put(SESSION_INSTANCE_CONTEXT_KEY, session);

			// Register in global registry for HITL recovery
			final Path finalWorkspace = workspace;
			config.threadId().ifPresent(threadId -> {
				SESSION_REGISTRY.put(threadId, new SessionEntry(session, finalWorkspace, this));
				log.debug("Registered shell session in global registry with threadId: {}", threadId);
			});
		} catch (Exception e) {
			cleanup(config);
			throw new RuntimeException("Failed to initialize shell session", e);
		}
	}

	/**
	 * Clean up shell session.
	 * This removes the session from both the context and the global registry.
	 */
	public void cleanup(RunnableConfig config) {
		try {
			// Try to get session from context first, then from registry
			ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
			if (session == null && !isReleased(config)) {
				session = getSessionFromRegistry(config);
			}
			if (session != null) {
				runShutdownCommands(session);
			}
		} finally {
			doCleanup(config);
		}
	}

	/**
	 * Run the shutdown commands on a session, best effort: a failing command is logged and
	 * the next one still runs.
	 */
	private void runShutdownCommands(ShellSession session) {
		for (String command : shutdownCommands) {
			try {
				session.execute(command, commandTimeout, maxOutputLines, maxOutputBytes);
			} catch (Exception e) {
				log.warn("Shutdown command failed: {}", command, e);
			}
		}
	}

	private void doCleanup(RunnableConfig config) {
		// Try to get session from context first
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		Path tempDir = (Path) config.context().get(SESSION_PATH_CONTEXT_KEY);
		// Once its run is released, the threadId of a config can belong to a later run:
		// a released config cleans up only the session it holds, and leaves the session
		// and the start lock registered for the threadId to that run.
		boolean released = isReleased(config);

		// If not in context, try to get from registry (HITL resume scenario)
		SessionEntry registryEntry = null;
		if (session == null && config.threadId().isPresent() && !released) {
			registryEntry = SESSION_REGISTRY.remove(config.threadId().get());
			if (registryEntry != null) {
				session = registryEntry.session();
				tempDir = registryEntry.workspacePath();
				log.debug("Removed shell session from global registry for threadId: {}", config.threadId().get());
			}
		} else if (session != null && config.threadId().isPresent()) {
			// Also remove from registry if we found it in context
			if (released) {
				ShellSession own = session;
				SESSION_REGISTRY.computeIfPresent(config.threadId().get(),
						(threadId, entry) -> entry.session() == own ? null : entry);
			}
			else {
				SESSION_REGISTRY.remove(config.threadId().get());
			}
		}
		if (!released) {
			config.threadId().ifPresent(SESSION_START_LOCKS::remove);
		}

		if (session != null) {
			session.close();
			config.context().remove(SESSION_INSTANCE_CONTEXT_KEY);
		}

		if (tempDir != null && useTemporaryWorkspace) {
			try {
				deleteDirectory(tempDir);
			} catch (IOException e) {
				log.warn("Failed to delete temporary directory: {}", tempDir, e);
			}
			config.context().remove(SESSION_PATH_CONTEXT_KEY);
		}
	}

	/**
	 * Attempt to recover a shell session from the global registry.
	 * This is used during HITL resume when the original context is lost.
	 *
	 * @param config the runnable config containing threadId
	 * @return the recovered session, or null if not found
	 */
	private ShellSession recoverSessionFromRegistry(RunnableConfig config) {
		return config.threadId().map(threadId -> {
			SessionEntry entry = SESSION_REGISTRY.get(threadId);
			if (entry != null) {
				// Checked again after the lookup: a session registered after the release
				// of this config's run belongs to a later run, and the release flag is set
				// before the release, so this read sees it.
				rejectIfReleased(config, "this call got it");
				log.info("Recovered shell session from global registry for threadId: {}. " +
						"Shell state (working directory, environment) is preserved.", threadId);
				// Put back into context for subsequent calls
				config.context().put(SESSION_INSTANCE_CONTEXT_KEY, entry.session());
				if (entry.workspacePath() != null) {
					config.context().put(SESSION_PATH_CONTEXT_KEY, entry.workspacePath());
				}
				return entry.session();
			}
			return null;
		}).orElse(null);
	}

	/**
	 * Start a session for a thread that has none. Parallel tool calls of the thread can
	 * get here together: under the thread's lock, only the first starts a session and the
	 * others take it from the registry. Two sessions would both be registered under the
	 * threadId, and cleanup would stop only the one registered last.
	 */
	private ShellSession startSessionOnFirstUse(RunnableConfig config, String threadId) {
		Object newLock = new Object();
		Object lock = SESSION_START_LOCKS.computeIfAbsent(threadId, key -> newLock);
		synchronized (lock) {
			if (SESSION_START_LOCKS.get(threadId) != lock) {
				// Cleanup dropped the lock while this call waited for it: the thread was
				// released, and a session started now would have no one to stop it.
				throw new IllegalStateException("Shell session for threadId " + threadId
						+ " was cleaned up while this command waited for it");
			}
			if (isReleased(config)) {
				// The thread was released after executeCommand checked the flag. The release
				// found nothing to stop then, and nothing would stop a session started now.
				// Checked under the lock: a release that sets the flag after this point finds
				// the lock and waits for the start.
				// Remove the lock only if this call registered it. A lock registered by another
				// call is removed by that call or by the release or cleanup of its run, which
				// can be a later run on the threadId whose calls are waiting for this lock.
				if (lock == newLock) {
					SESSION_START_LOCKS.remove(threadId, lock);
				}
				throw new IllegalStateException("Shell session for threadId " + threadId
						+ " was released before this command started");
			}
			ShellSession session = recoverSessionFromRegistry(config);
			if (session != null) {
				return session;
			}
			log.warn("Shell session not found in context or registry for threadId {}. " +
					"Creating new session for HITL recovery.", threadId);
			initialize(config);
			return (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		}
	}

	/**
	 * Get session from registry without removing it.
	 */
	private ShellSession getSessionFromRegistry(RunnableConfig config) {
		return config.threadId()
				.map(threadId -> SESSION_REGISTRY.get(threadId))
				.map(SessionEntry::session)
				.orElse(null);
	}

	/**
	 * Execute a command in the current shell session.
	 * <p>If the session is missing from the context (e.g. after a Human-in-the-Loop resume
	 * where a fresh {@link RunnableConfig} with an empty context is used), the method will:
	 * <ol>
	 *   <li>First attempt to recover the existing session from the global registry using threadId</li>
	 *   <li>If not found in registry, create a new session as fallback</li>
	 * </ol>
	 * This ensures shell state (working directory, environment variables) is preserved across HITL interrupts.</p>
	 */
	public CommandResult executeCommand(String command, RunnableConfig config) {
		rejectIfReleased(config, "this command started");
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		if (session == null) {
			// Try to recover from global registry using threadId
			session = recoverSessionFromRegistry(config);
			if (session == null) {
				// Only auto-initialize in the HITL recovery case (threadId present).
				// For truly uninitialized usage (no threadId), preserve the previous
				// behavior and fail fast rather than starting a new shell process
				// without lifecycle management.
				if (config.threadId().isPresent()) {
					session = startSessionOnFirstUse(config, config.threadId().get());
				}
				else {
					throw new IllegalStateException(
							"Shell session not initialized. Call initialize() before executeCommand() " +
									"or ensure lifecycle management (e.g., ShellToolAgentHook) is installed.");
				}
			}
		}

		log.info("Executing shell command: {}", command);
		CommandResult result = session.execute(command, commandTimeout, maxOutputLines, maxOutputBytes);

		// Apply redactions and track matches
		String output = result.getOutput();
		Map<String, List<String>> allMatches = new HashMap<>();

		for (RedactionRule rule : redactionRules) {
			RedactionResult redactionResult = rule.applyWithMatches(output);
			output = redactionResult.getRedactedContent();
			if (!redactionResult.getMatches().isEmpty()) {
				allMatches.computeIfAbsent(rule.getPiiType(), k -> new ArrayList<>())
					.addAll(redactionResult.getMatches());
			}
		}

		return new CommandResult(output, result.getExitCode(), result.isTimedOut(),
			result.isTruncatedByLines(), result.isTruncatedByBytes(),
			result.getTotalLines(), result.getTotalBytes(), allMatches,
			result.isSessionRestarted());
	}

	/**
	 * Restart the shell session.
	 * <p>If the session is missing from the context (e.g. after HITL resume),
	 * it will first attempt to recover from the global registry.</p>
	 */
	public void restartSession(RunnableConfig config) {
		rejectIfReleased(config, "this restart");
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		if (session == null) {
			// Try to recover from global registry (HITL resume scenario)
			session = recoverSessionFromRegistry(config);
		}
		if (session == null) {
			throw new IllegalStateException("Shell session not initialized. " +
					"Cannot restart a session that does not exist.");
		}

		// Keep the process and both output readers with the command that owns them.
		synchronized (session) {
			log.info("Restarting shell session");
			if (!session.restart()) {
				throw new IllegalStateException("Shell session has been closed");
			}
			for (String command : startupCommands) {
				session.execute(command, startupTimeout, maxOutputLines, maxOutputBytes);
			}
		}
	}

	public int getMaxOutputLines() {
		return maxOutputLines;
	}

	/**
	 * Clear the global session registry. Package-private for test isolation.
	 */
	static void clearSessionRegistry() {
		SESSION_REGISTRY.clear();
		SESSION_START_LOCKS.clear();
	}

	/**
	 * Check if a session is registered for the given threadId. Package-private for testing.
	 */
	static boolean isSessionInRegistry(String threadId) {
		return SESSION_REGISTRY.containsKey(threadId);
	}

	/**
	 * Stops the shell session registered for a thread, if there is one, as
	 * {@link #cleanup(RunnableConfig)} would. For callers that run an agent on a thread of
	 * their own and then discard the thread, such as sub-agent tasks: without a
	 * {@code ShellToolAgentHook}, {@link #executeCommand} starts a session for the thread
	 * on first use and nothing else stops it.
	 * <p>Unlike {@code cleanup}, this also stops the processes that the session's shell
	 * started and that still run: a command that is running or that outlived its timeout,
	 * and background jobs. Nothing is left to use or stop them once the thread is gone.</p>
	 * <p>If such a start is in flight, for example because a parallel tool call timed out
	 * while the startup commands ran, this waits for it and stops the session it started.
	 * Calls of the thread that wait for that start fail instead of starting another.</p>
	 * <p>A call of the thread that gets to run only after this returned is not rejected:
	 * nothing is remembered about a thread that had no session. Use
	 * {@link #prepareForRelease} and {@link #releaseSession(RunnableConfig)} for that.</p>
	 * <p>A failure of the cleanup is logged, not thrown.</p>
	 * @param threadId the thread whose session to stop
	 */
	public static void releaseSession(String threadId) {
		Object startLock = SESSION_START_LOCKS.get(threadId);
		if (startLock == null) {
			releaseRegisteredSession(threadId);
			return;
		}
		synchronized (startLock) {
			releaseRegisteredSession(threadId);
			SESSION_START_LOCKS.remove(threadId, startLock);
		}
	}

	/**
	 * Prepares the config of a run whose thread the caller will discard with
	 * {@link #releaseSession(RunnableConfig)}. Call it before the run starts: the run
	 * hands its tool calls copies of this config, which share the flag added here, and
	 * that flag is how a tool call that gets to run only after the release learns of it.
	 * @param config the config the run is started with
	 */
	public static void prepareForRelease(RunnableConfig config) {
		releaseFlag(config);
	}

	/**
	 * Releases the thread of a run, as {@link #releaseSession(String)} does, and makes
	 * the release final for the run: a tool call of the run that reaches
	 * {@link #executeCommand} or {@link #restartSession} afterwards fails, instead of
	 * starting a session or using the session of a later run on the same threadId. Such
	 * a call can be left behind when it timed out while still queued on a busy tool
	 * executor; the thread then has no session and no start in flight for the release to
	 * stop. {@link #cleanup} with a config of the run stops only the session that config
	 * holds.
	 * <p>This covers the calls whose config carries the flag of
	 * {@link #prepareForRelease}, which are those of the run the prepared config was
	 * passed to. A call with a config built without that context is not rejected, and
	 * neither is a later run on the same threadId with a config of its own.</p>
	 * @param config the config that was prepared and passed to the run
	 */
	public static void releaseSession(RunnableConfig config) {
		// Set the flag before looking for a start in flight: a start that read the flag
		// earlier has registered its lock by now, and one that reads it later fails.
		releaseFlag(config).set(true);
		config.threadId().ifPresent(ShellSessionManager::releaseSession);
	}

	private static AtomicBoolean releaseFlag(RunnableConfig config) {
		return (AtomicBoolean) config.context()
			.computeIfAbsent(SESSION_RELEASED_CONTEXT_KEY, key -> new AtomicBoolean());
	}

	private static boolean isReleased(RunnableConfig config) {
		return config.context().get(SESSION_RELEASED_CONTEXT_KEY) instanceof AtomicBoolean released
				&& released.get();
	}

	/**
	 * Fails a call whose run was released. Its threadId can belong to a later run by now,
	 * so the session found for it in the registry would be that run's.
	 */
	private static void rejectIfReleased(RunnableConfig config, String beforeWhat) {
		if (isReleased(config)) {
			throw new IllegalStateException("Shell session for threadId " + config.threadId().orElse(null)
					+ " was released before " + beforeWhat);
		}
	}

	private static void releaseRegisteredSession(String threadId) {
		SessionEntry entry = SESSION_REGISTRY.get(threadId);
		if (entry != null) {
			entry.session().stopDescendantsOnClose = true;
			try {
				entry.owner().cleanup(RunnableConfig.builder().threadId(threadId).build());
			}
			catch (RuntimeException e) {
				// Callers release in a finally block, where an exception would replace their
				// result. The cleanup unregisters and closes the session before it deletes
				// the workspace, the step that can fail.
				log.warn("Failed to clean up the shell session of threadId {}", threadId, e);
			}
		}
	}

	public Long getMaxOutputBytes() {
		return maxOutputBytes;
	}

	private void deleteDirectory(Path directory) throws IOException {
		if (Files.exists(directory)) {
			try (var stream = Files.walk(directory)) {
				stream.sorted(Comparator.reverseOrder())
					.forEach(path -> {
						try {
							Files.delete(path);
						} catch (IOException e) {
							log.warn("Failed to delete: {}", path, e);
						}
					});
			}
		}
	}

	/**
	 * Persistent shell session that executes commands sequentially.
	 * <p>This is a static nested class to avoid implicit reference to the outer
	 * {@link ShellSessionManager} instance, which could cause memory leaks when
	 * sessions are stored in the static {@link #SESSION_REGISTRY}.</p>
	 */
	private static class ShellSession {
		private static final Logger log = LoggerFactory.getLogger(ShellSession.class);
		private static final String DONE_MARKER_PREFIX = "__LC_SHELL_DONE__";

		private final Path workspace;
		private final List<String> command;
		private final Map<String, String> env;
		private final long terminationTimeout;
		private final boolean isWindows;
		private final boolean isPowerShell;
		private Process process;
		private BufferedWriter stdin;
		private BlockingQueue<OutputLine> outputQueue;
		// Cleanup must be able to stop an active command without taking the execute monitor.
		private final Object lifecycle = new Object();
		private volatile boolean closed;
		private volatile boolean stopDescendantsOnClose;

		/**
		 * The processes that the stopped shells of this session had started and that ran on
		 * when their shell was stopped. Guarded by {@link #lifecycle}.
		 */
		private final Set<ProcessHandle> leftRunning = new LinkedHashSet<>();

		ShellSession(Path workspace, List<String> command, Map<String, String> env, long terminationTimeout) {
			this.workspace = workspace;
			this.command = command;
			this.env = env;
			this.terminationTimeout = terminationTimeout;
			this.outputQueue = new LinkedBlockingQueue<>();
			// Detect shell type
			String shellCmd = command.isEmpty() ? "" : command.get(0).toLowerCase();
			this.isPowerShell = shellCmd.contains("powershell");
			this.isWindows = shellCmd.contains("cmd") || isPowerShell;
		}

		void start() throws IOException {
			ProcessBuilder pb = new ProcessBuilder(command);
			pb.directory(workspace.toFile());
			pb.environment().putAll(env);
			pb.redirectErrorStream(false); // Keep stderr separate for better error tracking

			process = pb.start();
			stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream()));
			// Fresh queue per process generation: reader threads of a previous
			// process may still offer their EOF markers after a restart, and those
			// stale markers must not leak into the new session's command output.
			outputQueue = new LinkedBlockingQueue<>();
			BlockingQueue<OutputLine> queue = outputQueue;
			// Capture this generation's process as well: a reader thread that
			// is only scheduled after a restart must not read the replacement
			// shell's streams into this generation's queue.
			Process currentProcess = process;

			// Start stdout reader thread
			new Thread(() -> {
				try (BufferedReader reader = new BufferedReader(new InputStreamReader(currentProcess.getInputStream()))) {
					String line;
					while ((line = reader.readLine()) != null) {
						queue.offer(new OutputLine("stdout", line));
					}
				} catch (IOException e) {
					log.debug("Stdout reader terminated", e);
				} finally {
					queue.offer(new OutputLine("stdout", null)); // EOF marker
				}
			}, "shell-stdout-reader").start();

			// Start stderr reader thread
			new Thread(() -> {
				try (BufferedReader reader = new BufferedReader(new InputStreamReader(currentProcess.getErrorStream()))) {
					String line;
					while ((line = reader.readLine()) != null) {
						queue.offer(new OutputLine("stderr", line));
					}
				} catch (IOException e) {
					log.debug("Stderr reader terminated", e);
				} finally {
					queue.offer(new OutputLine("stderr", null)); // EOF marker
				}
			}, "shell-stderr-reader").start();
		}

		boolean restart() {
			synchronized (lifecycle) {
				if (closed) {
					return false;
				}
				stopProcess();
				try {
					start();
					return true;
				}
				catch (IOException e) {
					throw new RuntimeException("Failed to restart shell session", e);
				}
			}
		}

		/**
		 * Stop the shell for good. If the thread of the session is being released or the
		 * startup failed, the processes that the shells of the session left running are
		 * stopped too.
		 */
		void close() {
			synchronized (lifecycle) {
				closed = true;
				stopProcess();
				if (stopDescendantsOnClose) {
					stopLeftRunning();
				}
				// Wake the collector even if a child inherited the shell's output pipe.
				outputQueue.offer(new OutputLine("stdout", null));
			}
		}

		private void stopLeftRunning() {
			// Collected before any of them is stopped: the processes that a stopped one had
			// started can no longer be found through it.
			Set<ProcessHandle> running = new LinkedHashSet<>();
			for (ProcessHandle left : leftRunning) {
				if (left.isAlive()) {
					running.add(left);
					left.descendants().forEach(running::add);
				}
			}
			leftRunning.clear();
			CompletableFuture<?>[] exits = running.stream()
				.filter(ProcessHandle::destroyForcibly)
				.map(ProcessHandle::onExit)
				.toArray(CompletableFuture[]::new);
			try {
				// They exit promptly. Waiting for it lets the caller delete the workspace,
				// which on Windows fails while it is the working directory of a process.
				CompletableFuture.allOf(exits).get(Math.min(terminationTimeout, 1000), TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (ExecutionException | TimeoutException e) {
				log.debug("Processes started by the shell have not exited yet", e);
			}
		}

		/**
		 * Remember the processes started by the shell while it still runs: once it has
		 * exited, they can no longer be found through it.
		 */
		private void rememberDescendants() {
			leftRunning.removeIf(left -> !left.isAlive());
			process.descendants().forEach(leftRunning::add);
		}

		private void stopProcess() {
			if (process == null || !process.isAlive()) {
				return;
			}

			rememberDescendants();
			try {
				stdin.write("exit\n");
				stdin.flush();
			} catch (IOException e) {
				log.debug("Failed to send exit command", e);
			}

			try {
				if (!process.waitFor(terminationTimeout, TimeUnit.MILLISECONDS)) {
					rememberDescendants();
					process.destroyForcibly();
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				rememberDescendants();
				process.destroyForcibly();
			}

			try {
				stdin.close();
			} catch (IOException e) {
				log.debug("Failed to close stdin", e);
			}
		}

		synchronized CommandResult execute(String command, long timeoutMs, int maxOutputLines, Long maxOutputBytes) {
			if (closed || process == null || !process.isAlive()) {
				throw new IllegalStateException("Shell session is not running");
			}

			String marker = DONE_MARKER_PREFIX + UUID.randomUUID().toString().replace("-", "");
			long deadline = System.currentTimeMillis() + timeoutMs;

			try {
				// Clear output queue
				outputQueue.clear();

				// Send command
				stdin.write(command);
				if (!command.endsWith("\n")) {
					stdin.write("\n");
				}
				
				// Send marker command based on shell type
				if (isPowerShell) {
					// PowerShell only sets $LASTEXITCODE for native programs and scripts. Capture
					// $? first so successful cmdlets still produce a numeric completion status,
					// while preserving the native exit code when one is available.
					stdin.write(String.format(
							"$__lcSucceeded = $?; $__lcNativeExit = $LASTEXITCODE; "
									+ "if ($__lcSucceeded) { $__lcExitCode = 0 } "
									+ "elseif ($null -ne $__lcNativeExit) { $__lcExitCode = $__lcNativeExit } "
									+ "else { $__lcExitCode = 1 }; "
									+ "Write-Output \"%s $__lcExitCode\"\n",
							marker));
				} else if (isWindows) {
					// Windows cmd.exe: use ERRORLEVEL
					stdin.write(String.format("echo %s %%ERRORLEVEL%%\n", marker));
				} else {
					// Unix/Linux: use $? for exit code
					stdin.write(String.format("printf '%s %%s\\n' $?\n", marker));
				}
				stdin.flush();

				// Collect output
				return collectOutput(marker, deadline, maxOutputLines, maxOutputBytes);

			} catch (IOException e) {
				throw new RuntimeException("Failed to execute command", e);
			}
		}

		private CommandResult collectOutput(String marker, long deadline, int maxOutputLines, Long maxOutputBytes) {
			OutputCollector collector = new OutputCollector(maxOutputLines, maxOutputBytes);
			Integer exitCode = null;
			boolean timedOut = false;
			boolean sessionRestarted = false;
			// Redirecting stdout can close the pipe while the command is still running.
			// Wait for the shell itself to exit or for the original command deadline.
			boolean stdoutEnded = false;
			boolean stderrEnded = false;

			while (true) {
				if (closed) {
					exitCode = -1;
					break;
				}
				if (stdoutEnded && !process.isAlive()) {
					exitCode = process.exitValue();
					drainRemaining(outputQueue, collector, stderrEnded);
					sessionRestarted = restart();
					break;
				}

				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					timedOut = true;
					log.warn("Command timed out, restarting session");
					sessionRestarted = restart();
					break;
				}

				try {
					// Poll in short slices once stdout has ended so shell exit
					// is noticed promptly even when no stderr is produced.
					OutputLine outputLine = outputQueue.poll(
							stdoutEnded ? Math.min(remaining, 50) : remaining, TimeUnit.MILLISECONDS);
					if (outputLine == null) {
						continue;
					}

					if (outputLine.content == null) {
						if ("stdout".equals(outputLine.source)) {
							stdoutEnded = true;
						}
						else if ("stderr".equals(outputLine.source)) {
							stderrEnded = true;
						}
						continue;
					}

					String line = outputLine.content;
					boolean completed = false;

					// Detect the completion marker (only in stdout). The marker is emitted by a
					// follow-up echo command, so it usually arrives on its own line. But when the
					// command's output has no trailing newline (e.g. `cat` of a file without a final
					// newline, or `printf` without `\n`), the line reader merges that trailing output
					// and the marker into a single line, so we look for the marker anywhere in the
					// line and preserve any real output that precedes it.
					//
					// We only treat the line as completion when the text following the marker parses
					// as the expected exit-status integer. A command that reads from stdin (e.g.
					// `cat`, `read`, `head -n1`) can consume and echo the injected marker command
					// itself before it ever runs; that echoed line contains the marker substring but
					// no valid trailing exit code, so it must NOT be treated as completion (otherwise
					// the command would be falsely reported as a successful run while still owning the
					// session). See #4740.
					if ("stdout".equals(outputLine.source)) {
						int markerIndex = line.indexOf(marker);
						if (markerIndex >= 0) {
							Integer parsedExitCode = parseExitCode(line.substring(markerIndex + marker.length()));
							if (parsedExitCode != null) {
								exitCode = parsedExitCode;
								// Keep any real output that was merged onto the marker line.
								line = line.substring(0, markerIndex);
								completed = true;
							}
						}
					}

					if (completed && line.isEmpty()) {
						break;
					}
					collector.add(outputLine.source, line);
					if (completed) {
						break;
					}

				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				}
			}

			return new CommandResult(collector.output(), exitCode, timedOut,
					collector.truncatedByLines, collector.truncatedByBytes,
					collector.totalLines, collector.totalBytes, sessionRestarted);
		}

		/**
		 * After the shell process has exited, briefly drain lines its reader
		 * threads may still be enqueueing (stderr diagnostics written just
		 * before exit), stopping at the stderr EOF marker or when the queue
		 * stays empty.
		 */
		private void drainRemaining(BlockingQueue<OutputLine> queue, OutputCollector collector,
				boolean stderrEnded) {
			if (stderrEnded) {
				return;
			}
			long drainDeadline = System.currentTimeMillis() + 1000;
			try {
				OutputLine line = queue.poll(200, TimeUnit.MILLISECONDS);
				while (line != null) {
					if (line.content == null) {
						if ("stderr".equals(line.source)) {
							return;
						}
					}
					else {
						collector.add(line.source, line.content);
					}
					long remaining = drainDeadline - System.currentTimeMillis();
					if (remaining <= 0) {
						return;
					}
					line = queue.poll(Math.min(remaining, 100), TimeUnit.MILLISECONDS);
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		/**
		 * Parse the exit status that the completion marker echoes after it (e.g. the {@code 0}
		 * in {@code <marker> 0}). Returns {@code null} when the text is empty or its first token
		 * is not an integer, which signals that this occurrence of the marker is not a genuine
		 * completion line (for example the marker command echoed back by a stdin-reading command).
		 */
		private Integer parseExitCode(String afterMarker) {
			String trimmed = afterMarker.trim();
			if (trimmed.isEmpty()) {
				return null;
			}
			try {
				return Integer.parseInt(trimmed.split("\\s+")[0]);
			} catch (NumberFormatException e) {
				return null;
			}
		}
	}

	/**
	 * Accumulates command output lines with the line/byte truncation limits.
	 */
	private static class OutputCollector {
		private final int maxOutputLines;
		private final Long maxOutputBytes;
		private final List<String> lines = new ArrayList<>();
		private int totalLines;
		private long totalBytes;
		private boolean truncatedByLines;
		private boolean truncatedByBytes;

		OutputCollector(int maxOutputLines, Long maxOutputBytes) {
			this.maxOutputLines = maxOutputLines;
			this.maxOutputBytes = maxOutputBytes;
		}

		void add(String source, String line) {
			totalLines++;
			// Format line with stderr label if needed
			String formattedLine = "stderr".equals(source) ? "[stderr] " + line : line;
			totalBytes += formattedLine.getBytes().length + 1; // +1 for newline
			if (totalLines <= maxOutputLines) {
				if (maxOutputBytes == null || totalBytes <= maxOutputBytes) {
					lines.add(formattedLine);
				}
				else {
					truncatedByBytes = true;
				}
			}
			else {
				truncatedByLines = true;
			}
		}

		String output() {
			return String.join("\n", lines);
		}
	}

	/**
	 * Output line with source (stdout/stderr).
	 */
	private static class OutputLine {
		final String source;
		final String content;

		OutputLine(String source, String content) {
			this.source = source;
			this.content = content;
		}
	}

	/**
	 * Result of command execution.
	 */
	public static class CommandResult {
		private final String output;
		private final Integer exitCode;
		private final boolean timedOut;
		private final boolean truncatedByLines;
		private final boolean truncatedByBytes;
		private final int totalLines;
		private final long totalBytes;
		private final Map<String, List<String>> redactionMatches;
		private final boolean sessionRestarted;

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes) {
			this(output, exitCode, timedOut, truncatedByLines, truncatedByBytes,
				 totalLines, totalBytes, new HashMap<>(), false);
		}

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes, boolean sessionRestarted) {
			this(output, exitCode, timedOut, truncatedByLines, truncatedByBytes,
				 totalLines, totalBytes, new HashMap<>(), sessionRestarted);
		}

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes, Map<String, List<String>> redactionMatches) {
			this(output, exitCode, timedOut, truncatedByLines, truncatedByBytes,
				 totalLines, totalBytes, redactionMatches, false);
		}

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes, Map<String, List<String>> redactionMatches,
					  boolean sessionRestarted) {
			this.output = output;
			this.exitCode = exitCode;
			this.timedOut = timedOut;
			this.truncatedByLines = truncatedByLines;
			this.truncatedByBytes = truncatedByBytes;
			this.totalLines = totalLines;
			this.totalBytes = totalBytes;
			this.redactionMatches = new HashMap<>(redactionMatches);
			this.sessionRestarted = sessionRestarted;
		}

		public String getOutput() { return output; }
		public Integer getExitCode() { return exitCode; }
		public boolean isTimedOut() { return timedOut; }
		/**
		 * Whether the shell session was restarted while running this command, so
		 * shell state (working directory, environment variables) was reset. This
		 * happens when the command ends the shell itself (e.g. `exit`) or times out.
		 */
		public boolean isSessionRestarted() { return sessionRestarted; }
		public boolean isTruncatedByLines() { return truncatedByLines; }
		public boolean isTruncatedByBytes() { return truncatedByBytes; }
		public int getTotalLines() { return totalLines; }
		public long getTotalBytes() { return totalBytes; }
		public Map<String, List<String>> getRedactionMatches() { return new HashMap<>(redactionMatches); }

		public boolean isSuccess() {
			return !timedOut && (exitCode == null || exitCode == 0);
		}
	}

	/**
	 * Result of redaction operation with match information.
	 */
	public static class RedactionResult {
		private final String redactedContent;
		private final List<String> matches;

		public RedactionResult(String redactedContent, List<String> matches) {
			this.redactedContent = redactedContent;
			this.matches = new ArrayList<>(matches);
		}

		public String getRedactedContent() { return redactedContent; }
		public List<String> getMatches() { return new ArrayList<>(matches); }
	}

	/**
	 * Redaction rule for sanitizing command output.
	 */
	public interface RedactionRule {
		/**
		 * Apply redaction to content and return redacted content with matches.
		 */
		RedactionResult applyWithMatches(String content);

		/**
		 * Get the PII type this rule detects.
		 */
		String getPiiType();
	}

	/**
	 * Simple pattern-based redaction rule.
	 */
	public static class PatternRedactionRule implements RedactionRule {
		private final Pattern pattern;
		private final String replacement;
		private final String piiType;

		public PatternRedactionRule(String pattern, String replacement, String piiType) {
			this.pattern = Pattern.compile(pattern);
			this.replacement = replacement;
			this.piiType = piiType;
		}

		@Override
		public RedactionResult applyWithMatches(String content) {
			List<String> matches = new ArrayList<>();
			java.util.regex.Matcher matcher = pattern.matcher(content);

			while (matcher.find()) {
				matches.add(matcher.group());
			}

			String redacted = matcher.replaceAll(replacement);
			return new RedactionResult(redacted, matches);
		}

		@Override
		public String getPiiType() {
			return piiType;
		}
	}

	public static class Builder {
		private Path workspaceRoot;
		private final List<String> startupCommands = new ArrayList<>();
		private final List<String> shutdownCommands = new ArrayList<>();
		private long commandTimeout = 30000; // 30 seconds
		private long startupTimeout = 10000; // 10 seconds
		private long terminationTimeout = 5000; // 5 seconds
		private int maxOutputLines = 1000;
		private Long maxOutputBytes = null;
		private List<String> shellCommand = getDefaultShellCommand();
		private final Map<String, String> environment = new HashMap<>();
		private final List<RedactionRule> redactionRules = new ArrayList<>();

		/**
		 * Get default shell command based on the operating system.
		 */
		private static List<String> getDefaultShellCommand() {
			String os = System.getProperty("os.name").toLowerCase();
			
			if (os.contains("windows")) {
				// Windows: use PowerShell for better compatibility and features
				return Arrays.asList("powershell.exe");
			} else if (os.contains("mac")) {
				// macOS: prefer zsh (default since Catalina), fallback to bash, then sh
				if (new File("/bin/zsh").exists()) {
					return Arrays.asList("/bin/zsh");
				} else if (new File("/bin/bash").exists()) {
					return Arrays.asList("/bin/bash");
				} else {
					return Arrays.asList("/bin/sh");
				}
			} else {
				// Linux and other Unix-like systems: prefer bash, fallback to sh
				if (new File("/bin/bash").exists()) {
					return Arrays.asList("/bin/bash");
				} else {
					return Arrays.asList("/bin/sh");
				}
			}
		}

		public Builder workspaceRoot(String path) {
			this.workspaceRoot = Path.of(path);
			return this;
		}

		public Builder workspaceRoot(Path path) {
			this.workspaceRoot = path;
			return this;
		}

		public Builder addStartupCommand(String command) {
			this.startupCommands.add(command);
			return this;
		}

		public Builder addShutdownCommand(String command) {
			this.shutdownCommands.add(command);
			return this;
		}

		public Builder setStartupCommand(List<String> commands) {
			this.startupCommands.addAll(commands);
			return this;
		}

		public Builder setShutdownCommand(List<String> commands) {
			this.shutdownCommands.addAll(commands);
			return this;
		}

		public Builder commandTimeout(long millis) {
			this.commandTimeout = millis;
			return this;
		}

		public Builder startupTimeout(long millis) {
			this.startupTimeout = millis;
			return this;
		}

		public Builder terminationTimeout(long millis) {
			this.terminationTimeout = millis;
			return this;
		}

		public Builder maxOutputLines(int lines) {
			this.maxOutputLines = lines;
			return this;
		}

		public Builder maxOutputBytes(long bytes) {
			this.maxOutputBytes = bytes;
			return this;
		}

		public Builder shellCommand(List<String> command) {
			this.shellCommand = new ArrayList<>(command);
			return this;
		}

		public Builder environment(Map<String, String> env) {
			this.environment.putAll(env);
			return this;
		}

		public Builder addRedactionRule(RedactionRule rule) {
			this.redactionRules.add(rule);
			return this;
		}

		public ShellSessionManager build() {
			return new ShellSessionManager(this);
		}
	}
}
