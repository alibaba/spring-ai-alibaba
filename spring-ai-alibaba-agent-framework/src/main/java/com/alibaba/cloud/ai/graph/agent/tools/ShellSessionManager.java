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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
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
	 * Global registry of shell sessions, keyed by threadId.
	 * This enables session recovery after HITL interrupts where the original
	 * RunnableConfig.context is lost but the threadId is preserved.
	 */
	private static final ConcurrentHashMap<String, SessionEntry> SESSION_REGISTRY = new ConcurrentHashMap<>();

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
			config.context().put(SESSION_INSTANCE_CONTEXT_KEY, session);

			// Register in global registry for HITL recovery
			final Path finalWorkspace = workspace;
			config.threadId().ifPresent(threadId -> {
				SESSION_REGISTRY.put(threadId, new SessionEntry(session, finalWorkspace));
				log.debug("Registered shell session in global registry with threadId: {}", threadId);
			});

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
		// Try to get session from context first
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		Path tempDir = (Path) config.context().get(SESSION_PATH_CONTEXT_KEY);

		// If not in context, try to get from registry (HITL resume scenario)
		SessionEntry registryEntry = null;
		if (session == null && config.threadId().isPresent()) {
			registryEntry = SESSION_REGISTRY.remove(config.threadId().get());
			if (registryEntry != null) {
				session = registryEntry.session();
				tempDir = registryEntry.workspacePath();
				log.debug("Removed shell session from global registry for threadId: {}", config.threadId().get());
			}
		} else if (session != null && config.threadId().isPresent()) {
			// Also remove from registry if we found it in context
			SESSION_REGISTRY.remove(config.threadId().get());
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
			result.getTotalLines(), result.getTotalBytes(), allMatches,
			result.isSessionRestarted());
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
	 * Check if a session is registered for the given threadId. Package-private for testing.
	 */
	static boolean isSessionInRegistry(String threadId) {
		return SESSION_REGISTRY.containsKey(threadId);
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
		/**
		 * Exit code stop() asks the shell to exit with. Distinctive on purpose:
		 * when collectOutput() tears down a shell whose command outcome was
		 * never observed, this code proves the exit was manager-initiated and
		 * must not be reported as the command's status. A command that exits
		 * with this very code on its own is reported as unknown (-1) instead,
		 * never as success.
		 */
		private static final int TEARDOWN_EXIT_CODE = 237;
		/**
		 * How long to keep collecting stderr after stdout reaches EOF while
		 * waiting for the shell to exit on its own, before tearing the session
		 * down. Still capped by the command deadline.
		 */
		private static final long SHELL_ENDED_GRACE_MS = 1200;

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
			terminated = false;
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

		Integer restart() {
			return restart(null);
		}

		/**
         * Restart, first stopping the current shell. When {@code drain} is given,
         * output lines the shell still produces while it is being stopped are
         * handed to it instead of being discarded with this generation's queue.
         * Returns the exit code observed while stopping, or null when the shell
         * never exited. A return of {@link #TEARDOWN_EXIT_CODE} means the shell
         * only exited because stop() told it to, so it says nothing about the
         * command that was running.
         */
		Integer restart(Consumer<OutputLine> drain) {
			Integer exitCode = stop(this.terminationTimeout, drain);
			try {
				start();
			}
			catch (IOException e) {
				throw new RuntimeException("Failed to restart shell session", e);
			}
			return exitCode;
		}

		Integer stop(long timeoutMs) {
			return stop(timeoutMs, null);
		}

		Integer stop(long timeoutMs, Consumer<OutputLine> drain) {
			if (process == null) {
				return null;
			}
			if (!process.isAlive()) {
				return process.exitValue();
			}

			terminated = true;
			try {
				// A distinctive exit code, not a bare `exit`: a bare exit would
				// report the status of the last command the shell ran (often
				// the injected completion-marker printf), which callers could
				// mistake for the outcome of the command being torn down.
				stdin.write("exit " + TEARDOWN_EXIT_CODE + "\n");
				stdin.flush();
			}
			catch (IOException e) {
				log.debug("Failed to send exit command", e);
			}

			BlockingQueue<OutputLine> queue = outputQueue;
			long stopDeadline = System.currentTimeMillis() + timeoutMs;
			try {
				while (process.isAlive()) {
					long remaining = stopDeadline - System.currentTimeMillis();
					if (remaining <= 0) {
						process.destroyForcibly();
						break;
					}
					if (drain == null) {
						if (process.waitFor(remaining, TimeUnit.MILLISECONDS)) {
							break;
						}
					}
					else {
						// Keep consuming this generation's queue while waiting
						// so stderr written before the shell exits is not lost
						// when restart() replaces the queue.
						OutputLine line = queue.poll(Math.min(remaining, 50), TimeUnit.MILLISECONDS);
						if (line != null) {
							drain.accept(line);
						}
					}
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				process.destroyForcibly();
			}

			try {
				stdin.close();
			}
			catch (IOException e) {
				log.debug("Failed to close stdin", e);
			}
			// The shell may only exit while stop() waits (e.g. a queued
			// `exit 7` after `exec >run.log` closed stdout): report that
			// code instead of discarding it. Null when it never exited.
			return process.isAlive() ? null : process.exitValue();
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
			OutputCollector collector = new OutputCollector(maxOutputLines, maxOutputBytes);
			Integer exitCode = null;
			boolean timedOut = false;
			boolean sessionRestarted = false;
			// Set when stdout reaches EOF: no completion marker can arrive on
			// the captured stdout any more. That does not prove the shell has
			// ended (`exec >run.log` closes stdout while the shell keeps
			// running), so stderr keeps being collected for a bounded grace
			// period, still capped by the command deadline.
			boolean shellEnded = false;
			boolean stderrEnded = false;
			long shellEndedGraceDeadline = Long.MAX_VALUE;

			while (true) {
				if (shellEnded && !process.isAlive()) {
					// The shell exited on its own (e.g. the command ran
					// `exit 4`, or `exec >run.log; sleep 1; exit 7`): its exit
					// code is the command outcome. Drain stderr the reader may
					// still be enqueueing, then restart for the next command.
					exitCode = process.exitValue();
					BlockingQueue<OutputLine> queue = outputQueue;
					drainRemaining(queue, collector, stderrEnded);
					log.warn("Shell session ended during command execution, restarting session");
					restart();
					sessionRestarted = true;
					break;
				}

				long remaining = Math.min(deadline, shellEndedGraceDeadline) - System.currentTimeMillis();
				if (remaining <= 0) {
					if (!shellEnded || deadline <= shellEndedGraceDeadline) {
						// The command deadline expired while the shell was
						// still alive. Stdout EOF must not suppress this: the
						// command may still be running with its stdout
						// redirected (`exec >run.log; sleep 2`).
						timedOut = true;
						log.warn("Command timed out, restarting session");
						restart();
						sessionRestarted = true;
					}
					else {
						// Stdout EOF, grace period over, shell still alive: the
						// command outcome was never observed (its completion
						// marker went to the redirected stdout). Tear the
						// session down, draining stderr while waiting, and
						// only trust an exit code the shell produced on its
						// own during that wait (e.g. a queued `exit 7`). The
						// teardown exit code, or no exit at all, means the
						// outcome is unknown: report -1, never success.
						BlockingQueue<OutputLine> queue = outputQueue;
						boolean[] stderrEndedRef = { stderrEnded };
						Integer stoppedExitCode = restart(line -> {
							if (line.content == null) {
								if ("stderr".equals(line.source)) {
									stderrEndedRef[0] = true;
								}
							}
							else {
								collector.add(line.source, line.content);
							}
						});
						drainRemaining(queue, collector, stderrEndedRef[0]);
						exitCode = (stoppedExitCode == null || stoppedExitCode == TEARDOWN_EXIT_CODE)
								? -1 : stoppedExitCode;
						sessionRestarted = true;
					}
					break;
				}

				try {
					// Poll in short slices once stdout has ended so shell exit
					// is noticed promptly even when no stderr is produced.
					OutputLine outputLine = outputQueue.poll(
							shellEnded ? Math.min(remaining, 50) : remaining, TimeUnit.MILLISECONDS);
					if (outputLine == null) {
						continue;
					}

					if (outputLine.content == null) {
						// EOF marker. Stdout EOF means the completion marker
						// can no longer arrive on the captured stdout: start
						// the bounded stderr-drain grace period instead of
						// waiting for the full command timeout. Stderr EOF
						// alone does not end the command (the marker still
						// arrives on stdout).
						if ("stdout".equals(outputLine.source) && !shellEnded) {
							shellEnded = true;
							shellEndedGraceDeadline = System.currentTimeMillis() + SHELL_ENDED_GRACE_MS;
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
