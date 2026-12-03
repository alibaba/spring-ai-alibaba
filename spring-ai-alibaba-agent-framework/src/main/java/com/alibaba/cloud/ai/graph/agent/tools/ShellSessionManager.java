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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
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
	 * Registry key the session in the context belongs to. {@code RunnableConfig} copies
	 * the context when a new run is derived with a different thread id, so the context
	 * alone cannot tell whether a session still belongs to the current run.
	 */
	private static final String SESSION_OWNER_CONTEXT_KEY = "_SHELL_SESSION_OWNER_";

	/**
	 * Prefix of the ownership token for a session that has no registry key. The token also
	 * carries this manager's {@link #sessionScope}: a threadless config can be reused by a
	 * different {@code ShellSessionManager}, and a shared token would let that manager
	 * adopt - then stop, or recursively delete the workspace of - a session it does not
	 * own.
	 */
	private static final String UNSCOPED_OWNER_PREFIX = "unscoped:";

	/**
	 * Global registry of shell sessions, keyed by threadId.
	 * This enables session recovery after HITL interrupts where the original
	 * RunnableConfig.context is lost but the threadId is preserved.
	 */
	private static final ConcurrentHashMap<String, SessionEntry> SESSION_REGISTRY = new ConcurrentHashMap<>();

	/**
	 * Striped locks, one per {@code floorMod(hash(key), LOCK_STRIPES)}. A map keyed by
	 * registry key would grow without bound in a long-running service that sees many
	 * thread ids, because neither cleanup nor {@link #clearSessionRegistry()} could
	 * safely release a lock another thread might be waiting on.
	 */
	private static final int LOCK_STRIPES = 64;

	private static final Object[] REGISTRY_LOCKS = new Object[LOCK_STRIPES];

	static {
		for (int i = 0; i < LOCK_STRIPES; i++) {
			REGISTRY_LOCKS[i] = new Object();
		}
	}

	/**
	 * Entry in the session registry, holding both the session and its workspace path.
	 */
	private record SessionEntry(ShellSession session, Path workspacePath) {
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

	/**
	 * Fingerprint of the shell configuration (workspace, shell command, startup
	 * commands, environment). Sessions with the same thread id but a different
	 * configuration belong to different shell tools and must not be reused across them,
	 * which is why the registry key is scoped by this value.
	 */
	private final String sessionScope;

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
		this.sessionScope = computeScope();
	}

	private String computeScope() {
		return computeScope(this.workspaceRoot == null ? null : this.workspaceRoot.toString(), this.shellCommand,
				this.startupCommands, this.environment);
	}

	/**
	 * Fingerprint of the shell configuration. Package-private so the encoding can be
	 * pinned by tests without having to build platform-specific paths.
	 */
	static String computeScope(String workspaceRoot, List<String> shellCommand, List<String> startupCommands,
			Map<String, String> environment) {
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			// Length-prefix every field. Joining values with a separator is ambiguous:
			// {A="1, B=2"} and {A="1", B="2"} otherwise serialize to the same string.
			// Tag the presence of the workspace as well: a sentinel path would collide
			// with a real directory that happens to carry the same name.
			digest.update((byte) (workspaceRoot == null ? 0 : 1));
			updateDigest(digest, workspaceRoot);
			updateDigest(digest, shellCommand);
			updateDigest(digest, startupCommands);
			var sortedEnvironment = new TreeMap<>(environment);
			digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(sortedEnvironment.size()).array());
			sortedEnvironment.forEach((name, value) -> {
				updateDigest(digest, name);
				updateDigest(digest, value);
			});
			return HexFormat.of().formatHex(digest.digest(), 0, 16);
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is unavailable", ex);
		}
	}

	private static void updateDigest(MessageDigest digest, List<String> values) {
		digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(values.size()).array());
		values.forEach(value -> updateDigest(digest, value));
	}

	private static void updateDigest(MessageDigest digest, String value) {
		byte[] bytes = Objects.toString(value, "").getBytes(StandardCharsets.UTF_8);
		digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
		digest.update(bytes);
	}

	/**
	 * Registry key for the given run, or {@code null} when the run has no thread id and
	 * therefore cannot be recovered after an interrupt.
	 */
	private String registryKey(RunnableConfig config) {
		return config.threadId().map(threadId -> this.sessionScope + ":" + threadId).orElse(null);
	}

	/**
	 * Token recorded in the context to mark which run owns the bound session.
	 */
	private String ownerToken(String registryKey) {
		return registryKey == null ? UNSCOPED_OWNER_PREFIX + this.sessionScope : registryKey;
	}

	/**
	 * Whether the session currently in the context belongs to this run. A config derived
	 * with {@code RunnableConfig.builder(other)} copies the context, so the session may
	 * still belong to another thread id - or to none, after {@code threadId(null)}.
	 */
	private boolean ownsContextSession(RunnableConfig config) {
		return Objects.equals(ownerToken(registryKey(config)), config.context().get(SESSION_OWNER_CONTEXT_KEY));
	}

	private static Object registryLock(String key) {
		return REGISTRY_LOCKS[Math.floorMod(key.hashCode(), LOCK_STRIPES)];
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
		String key = registryKey(config);
		if (key == null) {
			doInitialize(config);
			return;
		}
		// Serialize creation per registry key: two concurrent runs for the same thread
		// and shell configuration must not both start a shell and overwrite each other.
		synchronized (registryLock(key)) {
			doInitialize(config);
		}
	}

	private void doInitialize(RunnableConfig config) {
		// Reuse the session already bound to this thread. When a run pauses for a
		// Human-in-the-Loop review, is cancelled, or fails, the afterAgent cleanup never
		// runs and the registry still holds a live shell whose working directory and
		// environment have to be preserved. Creating a second session here would replace
		// the registry entry and leak the previous process for the lifetime of the JVM.
		ShellSession reusable = existingSession(config);
		if (reusable != null && reusable.isReusable()) {
			bind(config, reusable, existingWorkspace(config));
			log.info("Reusing the live shell session for thread {}", config.threadId().orElse("<none>"));
			return;
		}
		if (reusable != null) {
			// The session died or was interrupted mid-command; drop its leftovers before
			// starting over so a cancelled command cannot bleed into the next turn.
			doCleanup(config);
		}

		try {
			Path workspace = workspaceRoot;
			if (useTemporaryWorkspace) {
				Path tempDir = Files.createTempDirectory("shell_tool_");
				config.context().put(SESSION_PATH_CONTEXT_KEY, tempDir);

				workspace = tempDir;
			} else {
				Files.createDirectories(workspace);
			}

			// Claim the workspace before launching the process: when start() fails, the
			// catch block's cleanup must still recognise the temporary directory as ours
			// and delete it. Drop a session copied from another thread or manager first, so
			// a failed launch cannot make cleanup stop a shell this run does not own.
			if (!ownsContextSession(config)) {
				config.context().remove(SESSION_INSTANCE_CONTEXT_KEY);
				config.context().remove(SESSION_PATH_CONTEXT_KEY);
			}
			config.context().put(SESSION_OWNER_CONTEXT_KEY, ownerToken(registryKey(config)));

			ShellSession session = new ShellSession(workspace, shellCommand, environment, terminationTimeout);
			session.start();
			bind(config, session, workspace);

			log.info("Started shell session in workspace: {}", workspace);

			// Run startup commands
			for (String command : startupCommands) {
				CommandResult result = session.execute(command, startupTimeout, maxOutputLines, maxOutputBytes);
				if (result.isTimedOut() || (result.getExitCode() != null && result.getExitCode() != 0)) {
					throw new RuntimeException("Startup command failed: " + command + ", exit code: " + result.getExitCode());
				}
			}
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
		String key = registryKey(config);
		if (key == null) {
			runCleanup(config);
			return;
		}
		// Hold the same lock as initialize: a cleanup must not stop a shell while another
		// run is still deciding whether that shell can be reused.
		synchronized (registryLock(key)) {
			runCleanup(config);
		}
	}

	private void runCleanup(RunnableConfig config) {
		try {
			// Try to get session from context first, then from registry
			ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
			if (session == null) {
				session = getSessionFromRegistry(config);
			}
			if (session != null) {
				// Run shutdown commands
				for (String command : shutdownCommands) {
					try {
						session.execute(command, commandTimeout, maxOutputLines, maxOutputBytes);
					} catch (Exception e) {
						log.warn("Shutdown command failed: {}", command, e);
					}
				}
			}
		} finally {
			doCleanup(config);
		}
	}

	private void doCleanup(RunnableConfig config) {
		String key = registryKey(config);
		// Only trust the context when it is still owned by this run: a config derived
		// from another thread id - or with the thread id removed - carries the previous
		// session in its context.
		boolean owns = ownsContextSession(config);
		ShellSession session = null;
		Path tempDir = null;
		if (owns) {
			session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
			tempDir = (Path) config.context().get(SESSION_PATH_CONTEXT_KEY);
		}

		// If not in context, try to get from registry (HITL resume scenario)
		SessionEntry registryEntry = null;
		if (session == null && key != null) {
			registryEntry = SESSION_REGISTRY.remove(key);
			if (registryEntry != null) {
				session = registryEntry.session();
				tempDir = registryEntry.workspacePath();
				log.debug("Removed shell session from global registry for key: {}", key);
			}
		} else if (session != null && key != null) {
			// Also remove from registry if we found it in context
			SESSION_REGISTRY.remove(key);
		}

		if (session != null) {
			session.stop(terminationTimeout);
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

		if (owns) {
			config.context().remove(SESSION_OWNER_CONTEXT_KEY);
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
		String key = registryKey(config);
		if (key == null) {
			return null;
		}
		SessionEntry entry = SESSION_REGISTRY.get(key);
		if (entry == null) {
			return null;
		}
		log.info("Recovered shell session from global registry for key: {}. " +
				"Shell state (working directory, environment) is preserved.", key);
		// Put back into context for subsequent calls
		config.context().put(SESSION_INSTANCE_CONTEXT_KEY, entry.session());
		config.context().put(SESSION_OWNER_CONTEXT_KEY, ownerToken(key));
		if (entry.workspacePath() != null) {
			config.context().put(SESSION_PATH_CONTEXT_KEY, entry.workspacePath());
		}
		return entry.session();
	}

	/**
	 * Get session from registry without removing it.
	 */
	private ShellSession getSessionFromRegistry(RunnableConfig config) {
		String key = registryKey(config);
		SessionEntry entry = key == null ? null : SESSION_REGISTRY.get(key);
		return entry == null ? null : entry.session();
	}

	/**
	 * Session already bound to the run: the one stored in the context, or the one the
	 * registry kept for this thread after an unfinished run.
	 */
	private ShellSession existingSession(RunnableConfig config) {
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		if (session != null && ownsContextSession(config)) {
			return session;
		}
		return getSessionFromRegistry(config);
	}

	/**
	 * Workspace that belongs to {@link #existingSession(RunnableConfig)}, or {@code null}
	 * when neither the context nor the registry knows about one.
	 */
	private Path existingWorkspace(RunnableConfig config) {
		String key = registryKey(config);
		if (ownsContextSession(config)) {
			Path workspace = (Path) config.context().get(SESSION_PATH_CONTEXT_KEY);
			if (workspace != null) {
				return workspace;
			}
		}
		SessionEntry entry = key == null ? null : SESSION_REGISTRY.get(key);
		return entry == null ? null : entry.workspacePath();
	}

	/**
	 * Publish the session to the context and to the global registry in one place, so both
	 * stay consistent whether the session was created or reused.
	 */
	private void bind(RunnableConfig config, ShellSession session, Path workspace) {
		String key = registryKey(config);
		config.context().put(SESSION_INSTANCE_CONTEXT_KEY, session);
		// Always stamp the owner, including the unthreaded case: the context may have
		// been copied from a threaded config and must not keep that stale token.
		config.context().put(SESSION_OWNER_CONTEXT_KEY, ownerToken(key));
		if (workspace != null) {
			config.context().put(SESSION_PATH_CONTEXT_KEY, workspace);
		}
		if (key != null) {
			SESSION_REGISTRY.put(key, new SessionEntry(session, workspace));
			log.debug("Registered shell session in global registry with key: {}", key);
		}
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
					log.warn("Shell session not found in context or registry for threadId {}. " +
							"Creating new session for HITL recovery.", config.threadId().get());
					initialize(config);
					session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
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
			result.getTotalLines(), result.getTotalBytes(), allMatches);
	}

	/**
	 * Restart the shell session.
	 * <p>If the session is missing from the context (e.g. after HITL resume),
	 * it will first attempt to recover from the global registry.</p>
	 */
	public void restartSession(RunnableConfig config) {
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		if (session == null) {
			// Try to recover from global registry (HITL resume scenario)
			session = recoverSessionFromRegistry(config);
		}
		if (session == null) {
			throw new IllegalStateException("Shell session not initialized. " +
					"Cannot restart a session that does not exist.");
		}

		log.info("Restarting shell session");
		session.restart();

		// Re-run startup commands
		for (String command : startupCommands) {
			session.execute(command, startupTimeout, maxOutputLines, maxOutputBytes);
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
	}

	/**
	 * Check whether any configuration scope has a session registered for the given
	 * threadId. Package-private and test-only: it scans the registry, because production
	 * code always knows the full {@code scope:threadId} key and uses it directly.
	 */
	static boolean isSessionInRegistry(String threadId) {
		String suffix = ":" + threadId;
		return SESSION_REGISTRY.keySet().stream().anyMatch(key -> key.endsWith(suffix));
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
		private volatile boolean terminated;
		/**
		 * Set when a command could not run to completion because the calling thread was
		 * interrupted. The process is still alive but may still be executing the cancelled
		 * command, so its output must not be attributed to the next command.
		 */
		private volatile boolean interrupted;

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
			interrupted = false;
			stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream()));

			// Start stdout reader thread
			new Thread(() -> {
				try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
					String line;
					while ((line = reader.readLine()) != null) {
						outputQueue.offer(new OutputLine("stdout", line));
					}
				} catch (IOException e) {
					log.debug("Stdout reader terminated", e);
				} finally {
					outputQueue.offer(new OutputLine("stdout", null)); // EOF marker
				}
			}, "shell-stdout-reader").start();

			// Start stderr reader thread
			new Thread(() -> {
				try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
					String line;
					while ((line = reader.readLine()) != null) {
						outputQueue.offer(new OutputLine("stderr", line));
					}
				} catch (IOException e) {
					log.debug("Stderr reader terminated", e);
				} finally {
					outputQueue.offer(new OutputLine("stderr", null)); // EOF marker
				}
			}, "shell-stderr-reader").start();
		}

		boolean isAlive() {
			return process != null && process.isAlive();
		}

		/**
		 * Whether this session can serve another command. An interrupted session is still
		 * alive, but the cancelled command may keep writing output into the queue, so it
		 * has to be replaced instead of reused.
		 */
		boolean isReusable() {
			return isAlive() && !interrupted;
		}

		void restart() {
			stop(this.terminationTimeout);
			try {
				start();
			} catch (IOException e) {
				throw new RuntimeException("Failed to restart shell session", e);
			}
		}

		void stop(long timeoutMs) {
			if (process == null || !process.isAlive()) {
				return;
			}

			terminated = true;
			try {
				stdin.write("exit\n");
				stdin.flush();
			} catch (IOException e) {
				log.debug("Failed to send exit command", e);
			}

			try {
				if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
					process.destroyForcibly();
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				process.destroyForcibly();
			}

			try {
				stdin.close();
			} catch (IOException e) {
				log.debug("Failed to close stdin", e);
			}
		}

		synchronized CommandResult execute(String command, long timeoutMs, int maxOutputLines, Long maxOutputBytes) {
			if (process == null || !process.isAlive()) {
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
			List<String> lines = new ArrayList<>();
			int totalLines = 0;
			long totalBytes = 0;
			boolean truncatedByLines = false;
			boolean truncatedByBytes = false;
			Integer exitCode = null;
			boolean timedOut = false;

			while (true) {
				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					timedOut = true;
					log.warn("Command timed out, restarting session");
					restart();
					break;
				}

				try {
					OutputLine outputLine = outputQueue.poll(remaining, TimeUnit.MILLISECONDS);
					if (outputLine == null) {
						timedOut = true;
						restart();
						break;
					}

					// Skip EOF markers
					if (outputLine.content == null) {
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
								if (line.isEmpty()) {
									break;
								}
							}
						}
					}

					totalLines++;

					// Format line with stderr label if needed
					String formattedLine = line;
					if ("stderr".equals(outputLine.source)) {
						formattedLine = "[stderr] " + line;
					}

					totalBytes += formattedLine.getBytes().length + 1; // +1 for newline

					if (totalLines <= maxOutputLines) {
						if (maxOutputBytes == null || totalBytes <= maxOutputBytes) {
							lines.add(formattedLine);
						} else {
							truncatedByBytes = true;
						}
					} else {
						truncatedByLines = true;
					}

					if (completed) {
						break;
					}

				} catch (InterruptedException e) {
					// The command did not finish: the shell may still be running it, so the
					// session cannot serve another command.
					interrupted = true;
					Thread.currentThread().interrupt();
					break;
				}
			}

			String output = String.join("\n", lines);
			return new CommandResult(output, exitCode, timedOut, truncatedByLines,
				truncatedByBytes, totalLines, totalBytes);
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

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes) {
			this(output, exitCode, timedOut, truncatedByLines, truncatedByBytes,
				 totalLines, totalBytes, new HashMap<>());
		}

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes, Map<String, List<String>> redactionMatches) {
			this.output = output;
			this.exitCode = exitCode;
			this.timedOut = timedOut;
			this.truncatedByLines = truncatedByLines;
			this.truncatedByBytes = truncatedByBytes;
			this.totalLines = totalLines;
			this.totalBytes = totalBytes;
			this.redactionMatches = new HashMap<>(redactionMatches);
		}

		public String getOutput() { return output; }
		public Integer getExitCode() { return exitCode; }
		public boolean isTimedOut() { return timedOut; }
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
