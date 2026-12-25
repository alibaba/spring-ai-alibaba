/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.agent.tools;

import com.alibaba.cloud.ai.graph.RunnableConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ShellSessionManager}.
 * <p>
 * These tests verify the Session Registry functionality that enables shell session
 * recovery after Human-in-the-Loop (HITL) interrupts. When a graph is interrupted
 * and later resumed, the original RunnableConfig.context is lost, but the threadId
 * is preserved. The Session Registry allows the shell session to be recovered using
 * the threadId, preserving working directory and environment variables.
 * </p>
 *
 * @author AI Assistant
 */
class ShellSessionManagerTest {

	private static final String SESSION_INSTANCE_CONTEXT_KEY = "_SHELL_SESSION_";

	@TempDir
	Path tempDir;

	private ShellSessionManager sessionManager;
	private RunnableConfig config;
	private String threadId;

	@BeforeEach
	void setUp() {
		threadId = "test-thread-" + UUID.randomUUID();
		config = RunnableConfig.builder()
				.threadId(threadId)
				.build();
	}

	@AfterEach
	void tearDown() {
		if (sessionManager != null && config != null) {
			try {
				sessionManager.cleanup(config);
			} catch (Exception e) {
				// Ignore cleanup errors in teardown
			}
		}
		ShellSessionManager.clearSessionRegistry();
	}

	/**
	 * Create a ShellSessionManager using the platform default shell.
	 */
	private ShellSessionManager createSessionManager() {
		return ShellSessionManager.builder()
				.workspaceRoot(tempDir)
				.commandTimeout(10000)
				.startupTimeout(10000)
				.terminationTimeout(5000)
				.maxOutputLines(100)
				.build();
	}

	// ==================== Registry-Focused Tests (All OS) ====================
	// These tests verify the Session Registry mechanism using the platform default shell

	/**
	 * Test that session is registered in global registry on initialize with threadId.
	 */
	@Test
	void testSessionRegisteredOnInitialize() {
		sessionManager = createSessionManager();

		sessionManager.initialize(config);

		assertNotNull(config.context().get(SESSION_INSTANCE_CONTEXT_KEY),
				"Session should be stored in context after initialization");

		assertTrue(ShellSessionManager.isSessionInRegistry(threadId),
				"Session should be registered in global registry with threadId");
	}

	/**
	 * A persistent session has one stdin stream and one output queue, so concurrent
	 * commands must not consume each other's output or completion markers.
	 */
	@Test
	void testConcurrentCommandsInSameSessionRemainIsolated() throws Exception {
		sessionManager = createSessionManager();
		sessionManager.initialize(config);

		boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
		String firstCommand = isWindows ? "ping -n 2 127.0.0.1 > nul && echo first-only"
				: "sleep 0.2; printf 'first-only\\n'";
		String secondCommand = isWindows ? "ping -n 2 127.0.0.1 > nul && echo second-only"
				: "sleep 0.2; printf 'second-only\\n'";

		CountDownLatch start = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<ShellSessionManager.CommandResult> first = executor.submit(() -> {
				start.await();
				return sessionManager.executeCommand(firstCommand, config);
			});
			Future<ShellSessionManager.CommandResult> second = executor.submit(() -> {
				start.await();
				return sessionManager.executeCommand(secondCommand, config);
			});
			start.countDown();

			ShellSessionManager.CommandResult firstResult = first.get(5, TimeUnit.SECONDS);
			ShellSessionManager.CommandResult secondResult = second.get(5, TimeUnit.SECONDS);
			assertFalse(firstResult.isTimedOut());
			assertFalse(secondResult.isTimedOut());
			assertTrue(firstResult.getOutput().contains("first-only"));
			assertFalse(firstResult.getOutput().contains("second-only"));
			assertTrue(secondResult.getOutput().contains("second-only"));
			assertFalse(secondResult.getOutput().contains("first-only"));
		}
		catch (ExecutionException e) {
			throw (e.getCause() instanceof Exception exception) ? exception : e;
		}
		finally {
			executor.shutdownNow();
		}
	}

	/**
	 * Test that session can be recovered from registry when context is empty (HITL scenario).
	 */
	@Test
	void testSessionRecoveredFromRegistryOnEmptyContext() {
		sessionManager = createSessionManager();

		// Phase 1: Initialize session
		sessionManager.initialize(config);
		Object originalSession = config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		assertNotNull(originalSession, "Original session should exist");

		// Phase 2: Simulate HITL resume - new config with same threadId but empty context
		RunnableConfig resumedConfig = RunnableConfig.builder()
				.threadId(threadId)
				.build();

		assertNull(resumedConfig.context().get(SESSION_INSTANCE_CONTEXT_KEY),
				"Resumed config should have empty context");

		// Execute any command - this should trigger recovery from registry
		boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
		try {
			String cmd = isWindows ? "Write-Output 'test'" : "echo test";
			sessionManager.executeCommand(cmd, resumedConfig);
		} catch (Exception e) {
			// Command may fail/timeout, but session should still be recovered
		}

		// Verify session is now in resumed context (recovered from registry)
		Object recoveredSession = resumedConfig.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		assertNotNull(recoveredSession,
				"Session should be recovered from registry to context");
		assertSame(originalSession, recoveredSession,
				"Recovered session should be the same instance as original session");

		config = resumedConfig;
	}

	/**
	 * Test that cleanup removes session from global registry.
	 */
	@Test
	void testCleanupRemovesFromRegistry() {
		sessionManager = createSessionManager();

		sessionManager.initialize(config);

		assertTrue(ShellSessionManager.isSessionInRegistry(threadId),
				"Session should be in registry after initialization");

		sessionManager.cleanup(config);

		assertFalse(ShellSessionManager.isSessionInRegistry(threadId),
				"Session should be removed from registry after cleanup");

		config = null; // Prevent double cleanup in tearDown
	}

	/**
	 * Test that config without threadId doesn't use registry but still works.
	 */
	@Test
	void testConfigWithoutThreadIdSkipsRegistry() {
		sessionManager = createSessionManager();

		RunnableConfig noThreadConfig = RunnableConfig.builder().build();

		sessionManager.initialize(noThreadConfig);

		assertNotNull(noThreadConfig.context().get(SESSION_INSTANCE_CONTEXT_KEY),
				"Session should be stored in context even without threadId");

		sessionManager.cleanup(noThreadConfig);

		config = null; // Prevent tearDown cleanup
	}

	/**
	 * Test that multiple sessions with different threadIds are isolated in registry.
	 */
	@Test
	void testMultipleThreadIdsAreIsolatedInRegistry() {
		sessionManager = createSessionManager();

		String threadId1 = "isolated-thread-1-" + UUID.randomUUID();
		String threadId2 = "isolated-thread-2-" + UUID.randomUUID();

		RunnableConfig config1 = RunnableConfig.builder().threadId(threadId1).build();
		RunnableConfig config2 = RunnableConfig.builder().threadId(threadId2).build();

		try {
			sessionManager.initialize(config1);
			sessionManager.initialize(config2);

			assertTrue(ShellSessionManager.isSessionInRegistry(threadId1), "Session 1 should be in registry");
			assertTrue(ShellSessionManager.isSessionInRegistry(threadId2), "Session 2 should be in registry");

			Object session1 = config1.context().get(SESSION_INSTANCE_CONTEXT_KEY);
			Object session2 = config2.context().get(SESSION_INSTANCE_CONTEXT_KEY);
			assertNotSame(session1, session2, "Sessions for different threadIds should be different");

			sessionManager.cleanup(config1);

			assertFalse(ShellSessionManager.isSessionInRegistry(threadId1), "Session 1 should be removed after cleanup");
			assertTrue(ShellSessionManager.isSessionInRegistry(threadId2), "Session 2 should still be in registry");
		} finally {
			try {
				sessionManager.cleanup(config2);
			} catch (Exception e) {
				// Ignore
			}
		}

		config = null; // Prevent tearDown cleanup
	}

	/**
	 * Test that session recovery doesn't remove the session from registry.
	 * This allows for multiple recovery attempts (multiple HITL resumes).
	 */
	@Test
	void testRecoveryDoesNotRemoveFromRegistry() {
		sessionManager = createSessionManager();

		sessionManager.initialize(config);
		Object originalSession = config.context().get(SESSION_INSTANCE_CONTEXT_KEY);

		boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");

		// Simulate 3 HITL resumes
		for (int i = 0; i < 3; i++) {
			RunnableConfig resumedConfig = RunnableConfig.builder()
					.threadId(threadId)
					.build();

			assertTrue(ShellSessionManager.isSessionInRegistry(threadId),
					"Session should still be in registry before recovery attempt " + (i + 1));

			try {
				String cmd = isWindows ? "Write-Output 'recovery-" + i + "'" : "echo recovery-" + i;
				sessionManager.executeCommand(cmd, resumedConfig);
			} catch (Exception e) {
				// Command may fail, but recovery should happen
			}

			// Verify session was recovered to context
			Object recoveredSession = resumedConfig.context().get(SESSION_INSTANCE_CONTEXT_KEY);
			assertSame(originalSession, recoveredSession,
					"Same session should be recovered on attempt " + (i + 1));

			assertTrue(ShellSessionManager.isSessionInRegistry(threadId),
					"Session should remain in registry after recovery attempt " + (i + 1));

			// Clear context to simulate next HITL
		}
	}

	/**
	 * Test fallback to new session when not found in registry or context.
	 */
	@Test
	void testFallbackCreatesNewSessionWhenNotInRegistry() {
		sessionManager = createSessionManager();

		String newThreadId = "fresh-thread-" + UUID.randomUUID();
		RunnableConfig freshConfig = RunnableConfig.builder()
				.threadId(newThreadId)
				.build();

		try {
			assertFalse(ShellSessionManager.isSessionInRegistry(newThreadId),
					"Fresh threadId should not be in registry");

			boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
			try {
				String cmd = isWindows ? "Write-Output 'fallback'" : "echo fallback";
				sessionManager.executeCommand(cmd, freshConfig);
			} catch (Exception e) {
				// Command may fail
			}

			assertNotNull(freshConfig.context().get(SESSION_INSTANCE_CONTEXT_KEY),
					"New session should be created as fallback");

			assertTrue(ShellSessionManager.isSessionInRegistry(newThreadId),
					"New session should be registered in registry");
		} finally {
			sessionManager.cleanup(freshConfig);
		}

		config = null; // Prevent tearDown cleanup
	}

	/**
	 * Test that executeCommand throws IllegalStateException when called without
	 * threadId and without prior initialization. This prevents orphaned shell
	 * processes from being created when lifecycle management is not set up.
	 */
	@Test
	void testExecuteCommandThrowsWithoutThreadIdAndNoSession() {
		sessionManager = createSessionManager();

		RunnableConfig noThreadConfig = RunnableConfig.builder().build();

		// Attempting to execute command should throw IllegalStateException
		IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
			sessionManager.executeCommand("echo test", noThreadConfig);
		});

		assertTrue(exception.getMessage().contains("Shell session not initialized"),
				"Exception message should indicate uninitialized session");

		config = null; // Prevent tearDown cleanup
	}

	// ==================== Output Collection Tests (#4740, non-Windows) ====================
	// Reproduces #4740: a command whose output does not end with a newline (e.g. `cat` of a
	// file without a trailing newline) caused the completion marker to be merged onto the last
	// output line, so it was never detected and collectOutput hung until the command timed out.

	private ShellSessionManager newManager(Path workspace) {
		return ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(10000)
				.build();
	}

	@Test
	@Timeout(value = 15, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void cleanupStopsActiveCommandWithoutRestartingTheShell() throws Exception {
		sessionManager = ShellSessionManager.builder().workspaceRoot(tempDir)
				.commandTimeout(8000).terminationTimeout(100).build();
		sessionManager.initialize(config);
		var executor = Executors.newSingleThreadExecutor();
		try {
			var active = executor.submit(() -> sessionManager.executeCommand(
					"echo ready >started; sleep 2; echo late >completed", config));
			awaitCommandStart();
			sessionManager.cleanup(config);
			var result = active.get(3, TimeUnit.SECONDS);
			assertFalse(Files.exists(tempDir.resolve("completed")));
			assertFalse(result.isSuccess());
			assertFalse(result.isSessionRestarted());
			assertFalse(ShellSessionManager.isSessionInRegistry(threadId));
		}
		finally {
			executor.shutdownNow();
		}
	}

	private void awaitCommandStart() throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (!Files.exists(tempDir.resolve("started")) && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}
		assertTrue(Files.exists(tempDir.resolve("started")));
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void explicitRestartWaitsForTheRunningCommand() throws Exception {
		sessionManager = ShellSessionManager.builder().workspaceRoot(tempDir)
				.commandTimeout(8000).terminationTimeout(100).build();
		sessionManager.initialize(config);
		var executor = Executors.newFixedThreadPool(2);
		var release = tempDir.resolve("release");
		try {
			var active = executor.submit(() -> sessionManager.executeCommand(
					"echo ready >started; while [ ! -f release ]; do sleep 0.05; done; echo finished", config));
			awaitCommandStart();
			var restarting = new CountDownLatch(1);
			var restart = executor.submit(() -> {
				restarting.countDown();
				sessionManager.restartSession(config);
			});
			assertTrue(restarting.await(1, TimeUnit.SECONDS));
			assertThrows(TimeoutException.class, () -> restart.get(500, TimeUnit.MILLISECONDS));
			Files.writeString(release, "continue");
			var result = active.get(3, TimeUnit.SECONDS);
			assertEquals("finished", result.getOutput());
			assertEquals(0, result.getExitCode());
			assertFalse(result.isSessionRestarted());
			restart.get(3, TimeUnit.SECONDS);
			assertEquals("fresh", sessionManager.executeCommand("echo fresh", config).getOutput());
		}
		finally {
			Files.writeString(release, "continue");
			executor.shutdownNow();
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void outputWithoutTrailingNewlineIsCapturedAndDoesNotHang() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// printf without \n leaves no trailing newline, so the marker is merged onto
			// this line. Before the fix this hung until the command timed out.
			ShellSessionManager.CommandResult result = manager
					.executeCommand("printf 'hello-no-newline'", cfg);

			assertFalse(result.isTimedOut(), "command should not time out");
			assertEquals("hello-no-newline", result.getOutput());
			assertEquals(0, result.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void exitCodeIsParsedWhenMergedWithOutput() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// Output has no trailing newline AND the command fails: the non-zero exit code
			// must still be parsed from the line the marker was merged onto.
			ShellSessionManager.CommandResult result = manager
					.executeCommand("printf 'oops' && false", cfg);

			assertFalse(result.isTimedOut(), "command should not time out");
			assertEquals("oops", result.getOutput());
			assertEquals(1, result.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void normalOutputWithTrailingNewlineStillWorks() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand("printf 'a\\nb\\n'", cfg);

			assertFalse(result.isTimedOut(), "command should not time out");
			assertEquals("a\nb", result.getOutput());
			assertEquals(0, result.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void stdinReadingCommandDoesNotFalselyCompleteOnEchoedMarker() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		// Short timeout: this command can never complete normally, so keep the expected
		// timeout/restart fast.
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(3000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// `cat` with no argument reads from the session's stdin and consumes/echoes the
			// injected marker command before it ever runs. The echoed line contains the marker
			// substring but no valid trailing exit code, so it must NOT be treated as completion
			// — otherwise the command would be falsely reported as a successful (exitCode == null)
			// run while still owning the session. It should time out and restart instead.
			ShellSessionManager.CommandResult result = manager.executeCommand("cat", cfg);

			assertTrue(result.isTimedOut(), "stdin-consuming command must not falsely complete on echoed marker");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	// ==================== Output Collection Tests (#4740, Windows) ====================

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void powershellCmdletWithoutLastExitCodeCompletes() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// PowerShell cmdlets do not necessarily set $LASTEXITCODE. The completion
			// marker must still include a numeric status derived from $?.
			ShellSessionManager.CommandResult result = manager.executeCommand("Get-Location | Out-Null", cfg);

			assertFalse(result.isTimedOut(), "PowerShell cmdlet should not time out");
			assertEquals(0, result.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void powershellOutputWithoutTrailingNewlineIsCaptured() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager
					.executeCommand("[Console]::Write('hello-no-newline')", cfg);

			assertFalse(result.isTimedOut(), "PowerShell command should not time out");
			assertEquals("hello-no-newline", result.getOutput());
			assertEquals(0, result.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void powershellPreservesNativeProgramExitCode() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand("cmd.exe /c \"exit /b 7\"", cfg);

			assertFalse(result.isTimedOut(), "native command should not time out");
			assertEquals(7, result.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void timeoutDestroysPowerShellChildUnderCmdWrapper() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		// Allow PowerShell/cmd-wrapper startup enough time to create the marker, then
		// force destroyForcibly: the busy child under cmd.exe /c chcp 65001 must die
		// with the wrapper so restart cannot orphan timed-out work.
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(2500)
				.terminationTimeout(2000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-ps-tree-kill").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"Set-Content -Path started -Value ready; "
							+ "Set-Content -Path shellpid -Value $PID; "
							+ "1..300 | ForEach-Object { Add-Content -Path heartbeat -Value $_; "
							+ "Start-Sleep -Milliseconds 100 }",
					cfg);

			assertTrue(result.isTimedOut(), "long-running PowerShell command must time out");
			assertTrue(Files.exists(workspace.resolve("started")),
					"command should have started before the deadline");
			assertTrue(result.isSessionRestarted());

			long timedOutShellPid = Long.parseLong(
					Files.readString(workspace.resolve("shellpid")).trim());
			assertTrue(awaitProcessDead(timedOutShellPid, 3000),
					"timed-out PowerShell PID must exit after process-tree destroy");
			assertHeartbeatStable(workspace.resolve("heartbeat"), 1200);

			ShellSessionManager.CommandResult next = manager.executeCommand("Write-Output 'ok'", cfg);
			assertFalse(next.isTimedOut());
			assertEquals("ok", next.getOutput());
			assertEquals(0, next.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	/**
	 * Timed-out Unix commands must not resume later statements after descendants
	 * are forcibly killed. A runnable Bash that awaits children can continue
	 * {@code sleep 2; printf CONTINUED > after-timeout.txt} once sleep dies.
	 */
	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void timedOutUnixCommandDoesNotResumeAfterDescendantsKilled() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(150)
				.terminationTimeout(250)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("unix-no-resume").build();
		manager.initialize(cfg);
		try {
			Path continued = workspace.resolve("after-timeout.txt");
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"sleep 2; printf CONTINUED > after-timeout.txt",
					cfg);

			assertTrue(result.isTimedOut(), "sleep past commandTimeout must time out");
			assertTrue(result.isSessionRestarted());
			// Allow a racing resumed shell a moment to create the file if teardown
			// left Bash runnable (the regression under test).
			Thread.sleep(500);
			assertFalse(Files.exists(continued),
					"timed-out command must not run statements after forcibly killed prerequisites");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	/**
	 * Timeout restart must not politely wait for {@code exit} up to
	 * {@code terminationTimeout}. A short remaining sleep can finish inside that
	 * window, {@code waitFor} succeeds without SIGSTOP/destroy, and later
	 * statements still run while the caller already has {@code timedOut=true}.
	 */
	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void timedOutUnixCommandDoesNotResumeDuringGracefulExitWait() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(100)
				.terminationTimeout(2000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("unix-no-graceful-wait").build();
		manager.initialize(cfg);
		try {
			Path continued = workspace.resolve("after-timeout.txt");
			long started = System.nanoTime();
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"sleep 0.25; printf CONTINUED > after-timeout.txt",
					cfg);
			long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

			assertTrue(result.isTimedOut(), "sleep past commandTimeout must time out");
			assertTrue(result.isSessionRestarted());
			assertTrue(elapsedMs < 1500,
					() -> "forced timeout teardown must not burn terminationTimeout "
							+ "(elapsedMs=" + elapsedMs + ")");
			Thread.sleep(400);
			assertFalse(Files.exists(continued),
					"timed-out command must not finish remaining statements during exit wait");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	/**
	 * Same graceful-exit-wait hole on Windows PowerShell under the chcp wrapper:
	 * timeout teardown must force-destroy the tree instead of waiting for
	 * {@code exit} while {@code Start-Sleep} can still finish and write the file.
	 */
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void timedOutWindowsCommandDoesNotResumeDuringGracefulExitWait() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(200)
				.terminationTimeout(2000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("win-no-graceful-wait").build();
		manager.initialize(cfg);
		try {
			Path continued = workspace.resolve("after-timeout.txt");
			long started = System.nanoTime();
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"Start-Sleep -Milliseconds 400; Set-Content -Path after-timeout.txt -Value CONTINUED",
					cfg);
			long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

			assertTrue(result.isTimedOut(), "sleep past commandTimeout must time out");
			assertTrue(result.isSessionRestarted());
			assertTrue(elapsedMs < 1500,
					() -> "forced timeout teardown must not burn terminationTimeout "
							+ "(elapsedMs=" + elapsedMs + ")");
			Thread.sleep(500);
			assertFalse(Files.exists(continued),
					"timed-out command must not finish remaining statements during exit wait");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	/**
	 * Timed-out Unix commands that leave descendants must not install
	 * {@link ProcessHandle#onExit()} watchers. On JDK 17 those reaper threads keep
	 * polling after {@code get(timeout)} returns, so repeated timeouts under a
	 * non-reaping PID 1 can exhaust native threads. Destroy+await must only use
	 * bounded {@code isAlive()} polling.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void timedOutUnixChildrenDoNotAccumulateProcessReaperThreads() throws Exception {
		// OpenJDK 17 keeps idle process-reaper pool workers for ~60s. Starting the
		// first shell can create one; counting every name match then fails with
		// before=0, after=1 even though the leftover thread is parked in
		// SynchronousQueue.poll(), not watching a child. Warm the pool and ignore
		// idle cached workers so the assertion tracks real exit-watcher leaks.
		warmProcessReaperPool();
		int before = countActiveProcessReaperThreads();
		Path workspace = Files.createTempDirectory("shell_session_test_");

		for (int i = 0; i < 5; i++) {
			ShellSessionManager manager = ShellSessionManager.builder()
					.workspaceRoot(workspace)
					.commandTimeout(400)
					.terminationTimeout(1500)
					.build();
			RunnableConfig cfg = RunnableConfig.builder()
					.threadId("unix-reaper-" + i)
					.build();
			manager.initialize(cfg);
			try {
				ShellSessionManager.CommandResult result = manager.executeCommand(
						"sleep 120 & wait",
						cfg);
				assertTrue(result.isTimedOut(), "background+sleep command must time out");
				assertTrue(result.isSessionRestarted());
			}
			finally {
				manager.cleanup(cfg);
			}
		}

		// Allow any short-lived reapers from Process.waitFor to finish.
		long settleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		int after;
		do {
			Thread.sleep(100);
			after = countActiveProcessReaperThreads();
		}
		while (after > before && System.nanoTime() < settleDeadline);

		assertTrue(after <= before,
				() -> "process-reaper threads must not accumulate after timed-out Unix "
						+ "child destroy (before=" + before + ", after="
						+ countActiveProcessReaperThreads() + ")");
	}

	private static void warmProcessReaperPool() throws Exception {
		Process warmer = new ProcessBuilder("true").start();
		if (!warmer.waitFor(5, TimeUnit.SECONDS)) {
			warmer.destroyForcibly();
		}
		Thread.sleep(50);
	}

	/**
	 * Counts process-reaper threads that are actively watching a child, excluding
	 * OpenJDK's idle cached pool workers parked in {@code SynchronousQueue.poll}.
	 */
	private static int countActiveProcessReaperThreads() {
		int count = 0;
		for (var entry : Thread.getAllStackTraces().entrySet()) {
			String name = entry.getKey().getName();
			if (name == null || !name.startsWith("process reaper")) {
				continue;
			}
			if (isIdleCachedProcessReaper(entry.getValue())) {
				continue;
			}
			count++;
		}
		return count;
	}

	private static boolean isIdleCachedProcessReaper(StackTraceElement[] stack) {
		for (StackTraceElement frame : stack) {
			String className = frame.getClassName();
			String methodName = frame.getMethodName();
			if ("java.util.concurrent.SynchronousQueue".equals(className) && "poll".equals(methodName)) {
				return true;
			}
			if ("java.util.concurrent.ThreadPoolExecutor".equals(className) && "getTask".equals(methodName)) {
				return true;
			}
		}
		return false;
	}

	private static boolean awaitProcessDead(long pid, long timeoutMs) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
		while (System.nanoTime() < deadline) {
			if (ProcessHandle.of(pid).map(ph -> !ph.isAlive()).orElse(true)) {
				return true;
			}
			Thread.sleep(50);
		}
		return ProcessHandle.of(pid).map(ph -> !ph.isAlive()).orElse(true);
	}

	private static void assertHeartbeatStable(Path heartbeat, long windowMs) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(windowMs);
		long last = Files.exists(heartbeat) ? Files.size(heartbeat) : 0L;
		long stableSince = System.nanoTime();
		final long stableForMs = 300;
		while (System.nanoTime() < deadline) {
			Thread.sleep(50);
			long size = Files.exists(heartbeat) ? Files.size(heartbeat) : 0L;
			if (size != last) {
				last = size;
				stableSince = System.nanoTime();
				continue;
			}
			if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stableSince) >= stableForMs) {
				return;
			}
		}
		assertEquals(last, Files.exists(heartbeat) ? Files.size(heartbeat) : 0L,
				"heartbeat must stop growing after the timed-out PowerShell is destroyed");
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void exitCommandReturnsPromptlyWithOutputExitCodeAndRestartedSession() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// `exit` ends the shell itself, so the completion marker is never
			// printed. The command must return promptly with the output printed
			// before `exit` and the shell's exit code, instead of waiting for
			// the full command timeout and reporting a timeout.
			ShellSessionManager.CommandResult result = manager
					.executeCommand("echo before; exit 4", cfg);

			assertFalse(result.isTimedOut(), "exit command should not time out");
			assertEquals("before", result.getOutput());
			assertEquals(4, result.getExitCode());
			assertTrue(result.isSessionRestarted(),
					"session should be reported as restarted after the shell ended");

			// The next command runs in the restarted session.
			ShellSessionManager.CommandResult next = manager.executeCommand("echo after", cfg);
			assertFalse(next.isTimedOut(), "command after restart should not time out");
			assertEquals("after", next.getOutput());
			assertEquals(0, next.getExitCode());
			assertFalse(next.isSessionRestarted());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void exitCommandKeepsStderrWrittenBeforeShellEnded() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager
					.executeCommand("echo out; echo errline >&2; exit 3", cfg);

			assertFalse(result.isTimedOut(), "exit command should not time out");
			assertTrue(result.getOutput().contains("out"),
					"stdout before exit should be kept: " + result.getOutput());
			assertTrue(result.getOutput().contains("[stderr] errline"),
					"stderr before exit should be kept: " + result.getOutput());
			assertEquals(3, result.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void execRedirectThenExitReportsShellExitCode() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// `exec >run.log` closes the captured stdout without ending the
			// shell, so stdout EOF arrives while `sleep 2; exit 7` is still
			// queued. The result must carry the shell's real exit code, not
			// exitCode == null (which isSuccess() treats as success).
			ShellSessionManager.CommandResult result = manager
					.executeCommand("exec >run.log; sleep 2; exit 7", cfg);

			assertFalse(result.isTimedOut(), "exec-redirect command should not time out");
			assertEquals(7, result.getExitCode());
			assertFalse(result.isSuccess(), "exit 7 must not be reported as success");
			assertTrue(result.isSessionRestarted(),
					"session should be reported as restarted after the shell ended");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void execRedirectThenFailureDoesNotReportTeardownExitCode() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = ShellSessionManager.builder().workspaceRoot(workspace).commandTimeout(500).build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// The marker is redirected and the shell stays alive. Only the command
			// deadline can end this wait. Teardown must not supply a success code.
			ShellSessionManager.CommandResult result = manager
					.executeCommand("exec >run.log; false", cfg);

			assertTrue(result.isTimedOut());
			assertNull(result.getExitCode());
			assertFalse(result.isSuccess(), "unobserved outcome must not be reported as success");
			assertTrue(result.isSessionRestarted(),
					"session should be reported as restarted after stdout was redirected away");

			ShellSessionManager.CommandResult next = manager.executeCommand("echo after", cfg);
			assertEquals("after", next.getOutput());
			assertEquals(0, next.getExitCode());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 15, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void redirectedCommandKeepsItsFullDeadline(@TempDir Path workspace) throws Exception {
		ShellSessionManager manager = ShellSessionManager.builder().workspaceRoot(workspace)
				.commandTimeout(8000).terminationTimeout(100).build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("redirect-deadline").build();
		manager.initialize(cfg);
		try {
			var result = manager.executeCommand("exec >run.log; sleep 2; echo complete >completed; exit 0", cfg);
			assertFalse(result.isTimedOut());
			assertEquals(0, result.getExitCode());
			assertEquals("complete", Files.readString(workspace.resolve("completed")).trim());
			assertTrue(result.isSessionRestarted());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void execRedirectSleepPastTimeoutIsTimedOut() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(100)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// Stdout EOF from `exec >run.log` must not suppress the command
			// deadline: the shell is still running `sleep 2` when the 100 ms
			// timeout expires, so the result is a timeout, not a success
			// after waiting for the sleep to finish.
			ShellSessionManager.CommandResult result = manager
					.executeCommand("exec >run.log; sleep 2; exit 0", cfg);

			assertTrue(result.isTimedOut(), "command past its deadline should time out");
			assertFalse(result.isSuccess(), "timed-out command must not be reported as success");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void execRedirectKeepsStderrWrittenBeforeShellExits() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_test_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("test-thread").build();
		manager.initialize(cfg);
		try {
			// Stdout EOF arrives immediately, but the diagnostic is only
			// written to stderr one second later. Draining must continue
			// until the shell actually exits so the diagnostic is kept.
			ShellSessionManager.CommandResult result = manager
					.executeCommand("exec >run.log; sleep 1; echo diagnostic >&2; exit 7", cfg);

			assertFalse(result.isTimedOut(), "exec-redirect command should not time out");
			assertEquals(7, result.getExitCode());
			assertTrue(result.getOutput().contains("[stderr] diagnostic"),
					"stderr written after stdout EOF should be kept: " + result.getOutput());
			assertFalse(result.isSuccess(), "exit 7 must not be reported as success");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	// ==================== UTF-8 subprocess I/O (#5304) ====================
	// ShellSession must decode/encode process streams with UTF-8, not Charset.defaultCharset().
	// Commands below emit raw UTF-8 bytes for "你好世界" using ASCII-only shell syntax so the
	// test does not depend on the shell's own script encoding.

	private static final String UTF8_HELLO_WORLD = "你好世界";

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void utf8SubprocessOutputIsDecodedCorrectlyOnUnix() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_utf8_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("utf8-unix").build();
		manager.initialize(cfg);
		try {
			// UTF-8 bytes for 你好世界: E4 BD A0 E5 A5 BD E4 B8 96 E7 95 8C
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"printf '\\xe4\\xbd\\xa0\\xe5\\xa5\\xbd\\xe4\\xb8\\x96\\xe7\\x95\\x8c\\n'", cfg);

			assertFalse(result.isTimedOut(), "command should not time out");
			assertEquals(0, result.getExitCode());
			assertTrue(result.getOutput().contains(UTF8_HELLO_WORLD),
					() -> "expected UTF-8 text in output, got: " + result.getOutput()
							+ " (defaultCharset=" + java.nio.charset.Charset.defaultCharset() + ")");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void utf8SubprocessOutputIsDecodedCorrectlyOnWindows() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_utf8_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("utf8-win").build();
		manager.initialize(cfg);
		try {
			// Write raw UTF-8 bytes to the process stdout handle (bypasses PowerShell string encoding).
			String command = "$b=[byte[]](0xE4,0xBD,0xA0,0xE5,0xA5,0xBD,0xE4,0xB8,0x96,0xE7,0x95,0x8C,0x0A); "
					+ "[Console]::OpenStandardOutput().Write($b,0,$b.Length)";
			ShellSessionManager.CommandResult result = manager.executeCommand(command, cfg);

			assertFalse(result.isTimedOut(), "command should not time out");
			assertEquals(0, result.getExitCode());
			assertTrue(result.getOutput().contains(UTF8_HELLO_WORLD),
					() -> "expected UTF-8 text in output, got: " + result.getOutput()
							+ " (defaultCharset=" + java.nio.charset.Charset.defaultCharset() + ")");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void utf8CommandInputIsAcceptedByPowerShell() throws Exception {
		// Regression for Codex P2 on #5305: forcing UTF-8 Java writers without putting
		// Windows PowerShell on CP65001 turns '测试' into mojibake (娴嬭瘯) inside the shell.
		Path workspace = Files.createTempDirectory("shell_session_utf8_in_");
		ShellSessionManager manager = newManager(workspace);
		RunnableConfig cfg = RunnableConfig.builder().threadId("utf8-win-input").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult codePoints = manager.executeCommand(
					"$s='测试'; Write-Output ('CPS:' + (($s.ToCharArray() | ForEach-Object { [int]$_ }) -join ','))",
					cfg);
			assertFalse(codePoints.isTimedOut(), "command should not time out");
			assertEquals(0, codePoints.getExitCode());
			assertTrue(codePoints.getOutput().contains("CPS:27979,35797"),
					() -> "expected UTF-16 code points for 测试, got: " + codePoints.getOutput()
							+ " (defaultCharset=" + java.nio.charset.Charset.defaultCharset() + ")");

			ShellSessionManager.CommandResult nativeOut = manager.executeCommand(
					"Write-Output ([char]0x4F60+[char]0x597D+[char]0x4E16+[char]0x754C)", cfg);
			assertFalse(nativeOut.isTimedOut(), "command should not time out");
			assertEquals(0, nativeOut.getExitCode());
			assertTrue(nativeOut.getOutput().contains(UTF8_HELLO_WORLD),
					() -> "expected PowerShell native UTF-8 stdout, got: " + nativeOut.getOutput()
							+ " (defaultCharset=" + java.nio.charset.Charset.defaultCharset() + ")");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void customCmdShellAcceptsNativeEncodedCommandInput() throws Exception {
		// Custom shellCommand(List.of("cmd.exe")) cannot use the PS chcp+UTF-8 path:
		// interactive cmd+pipe emits More? on multibyte UTF-8 after chcp 65001.
		// Pair bare cmd with native/ANSI writers so type 测试.txt is not mojibaked.
		Path workspace = Files.createTempDirectory("shell_session_utf8_cmd_");
		Path target = workspace.resolve("测试.txt");
		Files.writeString(target, "CMD_NATIVE_OK", StandardCharsets.UTF_8);
		assertEquals(ShellSessionManager.windowsNativeIoCharset(),
				ShellSessionManager.processIoCharset(List.of("cmd.exe")));
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.shellCommand(List.of("cmd.exe"))
				.commandTimeout(10000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("utf8-win-cmd-input").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand("type 测试.txt", cfg);
			assertFalse(result.isTimedOut(),
					() -> "command should not time out, output=" + result.getOutput());
			assertEquals(0, result.getExitCode(),
					() -> "expected type to succeed, output=" + result.getOutput()
							+ " (ioCharset=" + ShellSessionManager.windowsNativeIoCharset()
							+ ", defaultCharset=" + java.nio.charset.Charset.defaultCharset() + ")");
			assertTrue(result.getOutput().contains("CMD_NATIVE_OK"),
					() -> "expected file contents via native stdin charset, got: " + result.getOutput()
							+ " (ioCharset=" + ShellSessionManager.windowsNativeIoCharset()
							+ ", defaultCharset=" + java.nio.charset.Charset.defaultCharset() + ")");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	// 你好世界 is 12 UTF-8 bytes; +1 newline = 13. With a non-UTF-8 default charset
	// (e.g. windows-1252), String.getBytes() would count 5 and miss the truncation.
	private static final long UTF8_HELLO_WORLD_LINE_BYTES =
			UTF8_HELLO_WORLD.getBytes(StandardCharsets.UTF_8).length + 1L;

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void maxOutputBytesUsesUtf8AccountingOnUnix() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_utf8_bytes_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(10000)
				.maxOutputBytes(10)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("utf8-bytes-unix").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"printf '\\xe4\\xbd\\xa0\\xe5\\xa5\\xbd\\xe4\\xb8\\x96\\xe7\\x95\\x8c\\n'", cfg);

			assertFalse(result.isTimedOut(), "command should not time out");
			assertEquals(0, result.getExitCode());
			assertEquals(UTF8_HELLO_WORLD_LINE_BYTES, result.getTotalBytes(),
					() -> "byte budget must use UTF-8 length, defaultCharset="
							+ java.nio.charset.Charset.defaultCharset());
			assertTrue(result.isTruncatedByBytes(),
					"13 UTF-8 bytes must exceed maxOutputBytes(10)");
			assertFalse(result.getOutput().contains(UTF8_HELLO_WORLD),
					"over-budget line must be omitted from output");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void maxOutputBytesUsesUtf8AccountingOnWindows() throws Exception {
		Path workspace = Files.createTempDirectory("shell_session_utf8_bytes_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.commandTimeout(10000)
				.maxOutputBytes(10)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("utf8-bytes-win").build();
		manager.initialize(cfg);
		try {
			String command = "$b=[byte[]](0xE4,0xBD,0xA0,0xE5,0xA5,0xBD,0xE4,0xB8,0x96,0xE7,0x95,0x8C,0x0A); "
					+ "[Console]::OpenStandardOutput().Write($b,0,$b.Length)";
			ShellSessionManager.CommandResult result = manager.executeCommand(command, cfg);

			assertFalse(result.isTimedOut(), "command should not time out");
			assertEquals(0, result.getExitCode());
			assertEquals(UTF8_HELLO_WORLD_LINE_BYTES, result.getTotalBytes(),
					() -> "byte budget must use UTF-8 length, defaultCharset="
							+ java.nio.charset.Charset.defaultCharset());
			assertTrue(result.isTruncatedByBytes(),
					"13 UTF-8 bytes must exceed maxOutputBytes(10)");
			assertFalse(result.getOutput().contains(UTF8_HELLO_WORLD),
					"over-budget line must be omitted from output");
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	// ==================== Shell executable-token detection ====================
	// Detection must use argv executable basenames (and wrapped binaries), not
	// joined.contains("cmd") — otherwise --rcfile /tmp/cmd-config/… flips Unix → Windows.

	@Test
	void shellDetectionIgnoresCmdSubstringInArgumentPaths() {
		List<String> bashWithCmdPath = Arrays.asList(
				"bash", "--rcfile", "/tmp/cmd-config/bashrc", "-i");
		assertFalse(ShellSessionManager.isWindowsShellCommand(bashWithCmdPath),
				"path segment cmd-config must not classify bash as Windows cmd");
		assertFalse(ShellSessionManager.isPowerShellCommand(bashWithCmdPath));

		List<String> zshWithCmdDir = Arrays.asList(
				"/bin/zsh", "-c", "source /home/user/cmd/setup.sh");
		assertFalse(ShellSessionManager.isWindowsShellCommand(zshWithCmdDir));
	}

	@Test
	void shellDetectionRecognizesCmdAndPowerShellExecutables() {
		assertTrue(ShellSessionManager.isWindowsShellCommand(List.of("cmd.exe")));
		assertTrue(ShellSessionManager.isWindowsShellCommand(List.of("C:\\Windows\\System32\\cmd.exe")));
		assertFalse(ShellSessionManager.isPowerShellCommand(List.of("cmd.exe")));

		assertTrue(ShellSessionManager.isPowerShellCommand(List.of("powershell.exe")));
		assertTrue(ShellSessionManager.isWindowsShellCommand(List.of("powershell.exe")));
		assertTrue(ShellSessionManager.isPowerShellCommand(
				List.of("C:\\Program Files\\PowerShell\\7\\pwsh.exe")));
		assertTrue(ShellSessionManager.isPowerShellCommand(List.of("pwsh")));
	}

	@Test
	void shellDetectionRecognizesPowerShellWrappedUnderCmd() {
		List<String> wrapped = Arrays.asList(
				"cmd.exe",
				"/d",
				"/c",
				"chcp 65001>nul & powershell.exe -NoLogo -NoProfile -Command -");
		assertTrue(ShellSessionManager.isPowerShellCommand(wrapped));
		assertTrue(ShellSessionManager.isWindowsShellCommand(wrapped));
		assertTrue(ShellSessionManager.isUtf8CodePageConfigured(wrapped));

		List<String> wrappedQuotedPath = Arrays.asList(
				"cmd.exe",
				"/c",
				"chcp 65001>nul & \"C:\\Program Files\\PowerShell\\7\\pwsh.exe\" -Command -");
		assertTrue(ShellSessionManager.isPowerShellCommand(wrappedQuotedPath));
		assertTrue(ShellSessionManager.isUtf8CodePageConfigured(wrappedQuotedPath));
	}

	@Test
	void utf8CodePageDetectionIgnoresPathSubstrings() {
		// Regression: joined.contains("chcp") && contains("65001") skipped the wrapper
		// when those digits appeared only inside an unrelated path / argument.
		assertFalse(ShellSessionManager.isUtf8CodePageConfigured(Arrays.asList(
				"powershell.exe", "-File", "C:\\tools\\chcp\\65001\\run.ps1")));
		assertFalse(ShellSessionManager.isUtf8CodePageConfigured(Arrays.asList(
				"pwsh", "-Command", "Get-Content C:\\chcp\\65001.txt")));
		assertFalse(ShellSessionManager.isUtf8CodePageConfigured(List.of("powershell.exe")));
		// Script text is not launch code-page configuration (single or split argv).
		assertFalse(ShellSessionManager.isUtf8CodePageConfigured(Arrays.asList(
				"powershell.exe", "-Command", "chcp 65001")));
		assertFalse(ShellSessionManager.isUtf8CodePageConfigured(Arrays.asList(
				"powershell.exe", "-Command", "chcp", "65001")));
		// PowerShell short -c must not be mistaken for cmd /c.
		assertFalse(ShellSessionManager.isUtf8CodePageConfigured(Arrays.asList(
				"powershell.exe", "-c", "chcp 65001")));
		assertEquals("",
				ShellSessionManager.windowsCmdCommandTail(Arrays.asList(
						"powershell.exe", "-c", "chcp 65001")));

		assertTrue(ShellSessionManager.isUtf8CodePageConfigured(Arrays.asList(
				"cmd.exe", "/c", "chcp 65001>nul & powershell.exe -Command -")));
		assertTrue(ShellSessionManager.isUtf8CodePageConfigured(Arrays.asList(
				"cmd.exe", "/c", "chcp", "65001>nul", "&", "powershell.exe")));
		assertTrue(ShellSessionManager.isUtf8CodePageConfigured(Arrays.asList(
				"chcp", "65001")));
	}

	@Test
	void shellDetectionIgnoresPowerShellBasenameInCmdArguments() {
		// Argument / path basenames must not flip cmd → PowerShell marker logic.
		assertFalse(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe", "/c", "echo powershell")));
		assertFalse(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe", "/c", "dir D:\\powershell")));
		assertFalse(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe", "/c", "type C:\\logs\\pwsh.txt")));
		assertTrue(ShellSessionManager.isWindowsShellCommand(Arrays.asList(
				"cmd.exe", "/c", "echo powershell")));

		// Multi-argv command tail: Windows receives one command line ("echo powershell"),
		// so the data argument "powershell" must not reset statement position.
		assertFalse(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe", "/k", "echo", "powershell")));
		assertFalse(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe", "/c", "dir", "D:\\powershell")));
		assertTrue(ShellSessionManager.isWindowsShellCommand(Arrays.asList(
				"cmd.exe", "/k", "echo", "powershell")));

		// Multi-argv wrap still detects PowerShell after & across argv boundaries.
		assertTrue(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe", "/c", "chcp", "65001>nul", "&", "powershell.exe", "-Command", "-")));
		assertTrue(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe",
				"/c",
				"C:\\Program Files\\PowerShell\\7\\pwsh.exe",
				"-Command",
				"-")));
	}

	@Test
	void shellDetectionHonorsCaretEscapedCmdStatementSeparators() {
		// cmd interprets ^& / ^| as literal data when the /c|/k line is first parsed —
		// not as statement boundaries. Mis-splitting flips cmd → PowerShell and sends
		// the wrong execute() completion marker / UTF-8 wrap.
		List<String> caretAmpCmd = Arrays.asList("cmd.exe", "/k", "echo ^&powershell");
		List<String> caretPipeCmd = Arrays.asList("cmd.exe", "/c", "echo ^|powershell");
		assertFalse(ShellSessionManager.isPowerShellCommand(caretAmpCmd));
		assertFalse(ShellSessionManager.isPowerShellCommand(caretPipeCmd));
		assertTrue(ShellSessionManager.isWindowsShellCommand(caretAmpCmd));
		assertEquals(List.of("echo"),
				ShellSessionManager.statementLeadingTokens("echo ^&powershell"));
		assertEquals(List.of("echo"),
				ShellSessionManager.statementLeadingTokens("echo ^|pwsh"));
		// P2 cascade: wrong classification would wrap under chcp+PS and emit PS markers.
		// Bare/caret cmd stays unwrapped (native I/O charset) with %ERRORLEVEL% markers.
		assertFalse(ShellSessionManager.usesPowerShellCompletionMarker(caretAmpCmd));
		assertSame(caretAmpCmd, ShellSessionManager.resolveWindowsLaunchCommand(caretAmpCmd));
		assertFalse(ShellSessionManager.usesPowerShellCompletionMarker(caretPipeCmd));
		assertSame(caretPipeCmd, ShellSessionManager.resolveWindowsLaunchCommand(caretPipeCmd));

		// Odd-length caret chain: ^^^& → first ^^ yields literal ^, then ^& escapes &.
		assertEquals(List.of("echo"),
				ShellSessionManager.statementLeadingTokens("echo ^^^&powershell"));
		assertFalse(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe", "/k", "echo ^^^&powershell")));
		assertFalse(ShellSessionManager.usesPowerShellCompletionMarker(Arrays.asList(
				"cmd.exe", "/k", "echo ^^^&powershell")));

		// Real separator after an escaped caret still starts a new statement:
		// ^^ escapes to a literal ^, leaving & as the boundary.
		assertTrue(ShellSessionManager.isPowerShellCommand(Arrays.asList(
				"cmd.exe", "/c", "echo ^^& powershell.exe -Command -")));
		assertEquals(List.of("echo", "powershell.exe"),
				ShellSessionManager.statementLeadingTokens("echo ^^& powershell.exe -Command -"));

		// Unescaped & after a caret-escaped fragment still injects chcp into the existing
		// cmd /c tail — never nest-wraps or appends -Command - after the /c string.
		List<String> mixed = Arrays.asList(
				"cmd.exe", "/c", "echo ^&literal & powershell.exe -Command -");
		assertTrue(ShellSessionManager.isPowerShellCommand(mixed));
		assertEquals(List.of("echo", "powershell.exe"),
				ShellSessionManager.statementLeadingTokens(
						"echo ^&literal & powershell.exe -Command -"));
		assertTrue(ShellSessionManager.usesPowerShellCompletionMarker(mixed));
		List<String> mixedLaunch = ShellSessionManager.resolveWindowsLaunchCommand(mixed);
		assertEquals(Arrays.asList(
				"cmd.exe",
				"/c",
				"chcp 65001>nul & echo ^&literal & powershell.exe -Command -"),
				mixedLaunch);
		assertTrue(ShellSessionManager.isUtf8CodePageConfigured(mixedLaunch));
	}

	@Test
	void resolveWindowsLaunchInjectsChcpIntoExistingCmdPowerShellWithoutNestWrap() {
		// Regression: wrapPowerShellWithUtf8CodePage used to treat cmd.exe argv as bare
		// PowerShell, miss -Command - nested in the /c string, append -NoLogo/-Command -,
		// and nest another cmd /d /c chcp… — breaking interactive launch.
		List<String> cmdHostsPs = Arrays.asList(
				"cmd.exe", "/c", "powershell.exe -Command -");
		List<String> injected = ShellSessionManager.resolveWindowsLaunchCommand(cmdHostsPs);
		assertEquals(Arrays.asList(
				"cmd.exe", "/c", "chcp 65001>nul & powershell.exe -Command -"),
				injected);
		assertEquals(3, injected.size());
		assertFalse(injected.contains("-NoLogo"));
		assertFalse(injected.contains("-NoProfile"));
		assertTrue(ShellSessionManager.isUtf8CodePageConfigured(injected));
		assertSame(injected, ShellSessionManager.resolveWindowsLaunchCommand(injected));

		// Preserve existing cmd switches (/d) and collapse multi-argv PS tails into one
		// /c string with ArgvQuote for spaced paths.
		List<String> multiArgv = Arrays.asList(
				"cmd.exe",
				"/d",
				"/c",
				"C:\\Program Files\\PowerShell\\7\\pwsh.exe",
				"-Command",
				"-");
		List<String> multiLaunch = ShellSessionManager.resolveWindowsLaunchCommand(multiArgv);
		assertEquals(Arrays.asList(
				"cmd.exe",
				"/d",
				"/c",
				"chcp 65001>nul & \"C:\\Program Files\\PowerShell\\7\\pwsh.exe\" -Command -"),
				multiLaunch);
		assertTrue(ShellSessionManager.isUtf8CodePageConfigured(multiLaunch));

		// Direct wrap on a cmd-hosted PS form must inject, not nest-wrap.
		assertEquals(injected,
				ShellSessionManager.wrapPowerShellWithUtf8CodePage(cmdHostsPs));

		// Bare PowerShell still gets the full fresh wrapper with stdin defaults.
		assertEquals(Arrays.asList(
				"cmd.exe", "/d", "/v:off", "/c",
				"chcp 65001>nul & powershell.exe -NoLogo -NoProfile -Command -"),
				ShellSessionManager.resolveWindowsLaunchCommand(List.of("powershell.exe")));
	}

	@Test
	void windowsCmdCommandTailJoinsAfterCommandSwitch() {
		assertEquals("echo powershell",
				ShellSessionManager.windowsCmdCommandTail(
						Arrays.asList("cmd.exe", "/k", "echo", "powershell")));
		assertEquals("chcp 65001>nul & powershell.exe -Command -",
				ShellSessionManager.windowsCmdCommandTail(Arrays.asList(
						"cmd.exe", "/d", "/v:off", "/c",
						"chcp 65001>nul & powershell.exe -Command -")));
		// Bare & stays unquoted so statementLeadingTokens can split; > triggers quoting.
		assertEquals("chcp \"65001>nul\" & powershell.exe -Command -",
				ShellSessionManager.windowsCmdCommandTail(Arrays.asList(
						"cmd.exe", "/c", "chcp", "65001>nul", "&",
						"powershell.exe", "-Command", "-")));
		assertEquals(
				"\"C:\\Program Files\\PowerShell\\7\\pwsh.exe\" -Command -",
				ShellSessionManager.windowsCmdCommandTail(Arrays.asList(
						"cmd.exe",
						"/c",
						"C:\\Program Files\\PowerShell\\7\\pwsh.exe",
						"-Command",
						"-")));
		assertEquals("",
				ShellSessionManager.windowsCmdCommandTail(List.of("cmd.exe", "/d")));
	}

	@Test
	void statementLeadingTokensSkipsNonCommandPositions() {
		assertEquals(List.of("chcp", "powershell.exe"),
				ShellSessionManager.statementLeadingTokens(
						"chcp 65001>nul & powershell.exe -NoLogo -Command -"));
		assertEquals(List.of("chcp", "C:\\Program Files\\PowerShell\\7\\pwsh.exe"),
				ShellSessionManager.statementLeadingTokens(
						"chcp 65001>nul & \"C:\\Program Files\\PowerShell\\7\\pwsh.exe\" -Command -"));
		assertEquals(List.of("echo"),
				ShellSessionManager.statementLeadingTokens("echo powershell"));
		assertEquals(List.of("dir"),
				ShellSessionManager.statementLeadingTokens("dir D:\\powershell"));
	}

	@Test
	void isExecutableNamedMatchesBaseNameOnly() {
		assertTrue(ShellSessionManager.isExecutableNamed("powershell.exe", "powershell"));
		assertTrue(ShellSessionManager.isExecutableNamed(
				"C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "powershell"));
		assertTrue(ShellSessionManager.isExecutableNamed("/usr/bin/pwsh", "pwsh"));
		assertFalse(ShellSessionManager.isExecutableNamed("/tmp/cmd-config/bashrc", "cmd"));
		assertFalse(ShellSessionManager.isExecutableNamed("cmd-config", "cmd"));
		assertTrue(ShellSessionManager.isExecutableNamed("cmd", "cmd"));
		assertTrue(ShellSessionManager.isExecutableNamed("CMD.EXE", "cmd"));
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisabledOnOs(OS.WINDOWS)
	void bashRcfilePathContainingCmdDoesNotTimeout() throws Exception {
		// Regression: joined.contains("cmd") misclassified this launch as Windows, so
		// execute() emitted %ERRORLEVEL% markers that bash printed literally and the
		// session timed out waiting for a numeric exit code.
		Path rcDir = Files.createTempDirectory("cmd-config");
		Path rcfile = rcDir.resolve("bashrc");
		Files.writeString(rcfile, "# empty rc for shell tool test\n");

		Path workspace = Files.createTempDirectory("shell_session_rcfile_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.shellCommand(Arrays.asList("bash", "--rcfile", rcfile.toString(), "-i"))
				.commandTimeout(10000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("bash-rcfile-cmd-path").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand("echo RCFILE_OK", cfg);
			assertFalse(result.isTimedOut(),
					() -> "bash --rcfile with cmd in path must complete, output=" + result.getOutput());
			assertEquals(0, result.getExitCode());
			assertTrue(result.getOutput().contains("RCFILE_OK"),
					() -> "expected echo output, got: " + result.getOutput());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	// ==================== Windows cmd launch quoting ====================
	// resolveLaunchCommand wraps PowerShell under `cmd.exe /c chcp 65001>nul & …`.
	// A bare String.join breaks paths/args with spaces or cmd metacharacters.

	@Test
	void quoteWindowsCmdArgumentPreservesSpacesAndMetacharacters() {
		assertEquals("powershell.exe", ShellSessionManager.quoteWindowsCmdArgument("powershell.exe"));
		assertEquals("\"C:\\Program Files\\PowerShell\\7\\pwsh.exe\"",
				ShellSessionManager.quoteWindowsCmdArgument("C:\\Program Files\\PowerShell\\7\\pwsh.exe"));
		assertEquals("\"C:\\Program Files (x86)\\pwsh.exe\"",
				ShellSessionManager.quoteWindowsCmdArgument("C:\\Program Files (x86)\\pwsh.exe"));
		assertEquals("\"C:\\tmp\\shell&amp\\pwsh.exe\"",
				ShellSessionManager.quoteWindowsCmdArgument("C:\\tmp\\shell&amp\\pwsh.exe"));
		assertEquals("\"\"", ShellSessionManager.quoteWindowsCmdArgument(""));
		assertEquals("^\"a\\^\"b^\"", ShellSessionManager.quoteWindowsCmdArgument("a\"b"));
		// Trailing backslashes are doubled only when the argument is quoted.
		assertEquals("C:\\dir\\", ShellSessionManager.quoteWindowsCmdArgument("C:\\dir\\"));
		assertEquals("\"C:\\dir with space\\\\\"",
				ShellSessionManager.quoteWindowsCmdArgument("C:\\dir with space\\"));
		// cmd expands %VAR% even inside quotes — double each % so a literal path segment
		// named %USERNAME% survives the /c wrapper.
		assertEquals("\"C:\\tools\\%__LC_LITERAL_PERCENT__%USERNAME%__LC_LITERAL_PERCENT__%\\powershell.exe\"",
				ShellSessionManager.quoteWindowsCmdArgument("C:\\tools\\%USERNAME%\\powershell.exe"));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	void embeddedQuotesAndCmdMetacharactersRoundTrip() throws Exception {
		Path script = Files.createTempFile("shell argv ", ".ps1");
		Files.writeString(script, "[Console]::WriteLine($args[0])");
		try {
			for (String argument : List.of("a\"&b", "a\"|b", "a\"^b", "a\"(b)", "a\"%USERNAME%!b", "a\\\"&b\\")) {
				ProcessBuilder builder = new ProcessBuilder("cmd.exe", "/d", "/v:off", "/c",
						"chcp 65001>nul & " + ShellSessionManager.joinWindowsCmdArguments(List.of(
								"powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script.toString(), argument)));
				builder.environment().put("__LC_LITERAL_PERCENT__", "%");
				Process child = builder.redirectErrorStream(true).start();
				try {
					assertTrue(child.waitFor(10, TimeUnit.SECONDS));
					assertEquals(0, child.exitValue(), () -> { try { return new String(child.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); } });
					assertEquals(argument, new String(child.getInputStream().readAllBytes(),
							java.nio.charset.StandardCharsets.UTF_8).stripTrailing());
				}
				finally {
					child.descendants().forEach(ProcessHandle::destroyForcibly);
					child.destroyForcibly();
				}
			}
		}
		finally {
			Files.deleteIfExists(script);
		}
	}
	@Test
	void wrapPowerShellRecognizesStdinCommandAliases() {
		assertTrue(ShellSessionManager.hasPowerShellStdinCommandMode(
				Arrays.asList("powershell.exe", "-NoProfile", "-c", "-")));
		assertTrue(ShellSessionManager.hasPowerShellStdinCommandMode(
				Arrays.asList("powershell.exe", "-Command", "-")));
		assertTrue(ShellSessionManager.hasPowerShellStdinCommandMode(
				Arrays.asList("pwsh", "/c", "-")));
		assertTrue(ShellSessionManager.hasPowerShellStdinCommandMode(
				Arrays.asList("pwsh", "/Command", "-")));
		assertFalse(ShellSessionManager.hasPowerShellStdinCommandMode(
				Arrays.asList("powershell.exe", "-NoProfile")));
		assertFalse(ShellSessionManager.hasPowerShellStdinCommandMode(
				Arrays.asList("powershell.exe", "-Command", "Get-Date")));
		// -Configuration must not be treated as -c / -Command.
		assertFalse(ShellSessionManager.hasPowerShellStdinCommandMode(
				Arrays.asList("powershell.exe", "-Configuration", "-")));

		List<String> wrappedShort = ShellSessionManager.wrapPowerShellWithUtf8CodePage(
				Arrays.asList("powershell.exe", "-NoProfile", "-c", "-"));
		assertEquals(Arrays.asList("cmd.exe", "/d", "/v:off", "/c",
				"chcp 65001>nul & powershell.exe -NoProfile -c -"), wrappedShort);
		assertFalse(wrappedShort.get(4).contains("-Command"),
				"must not append a second -Command - after an existing -c -");

		List<String> wrappedBare = ShellSessionManager.wrapPowerShellWithUtf8CodePage(
				List.of("powershell.exe"));
		assertEquals(Arrays.asList("cmd.exe", "/d", "/v:off", "/c",
				"chcp 65001>nul & powershell.exe -NoLogo -NoProfile -Command -"), wrappedBare);

		List<String> wrappedPercentPath = ShellSessionManager.wrapPowerShellWithUtf8CodePage(
				List.of("C:\\tools\\%USERNAME%\\powershell.exe"));
		assertEquals(Arrays.asList("cmd.exe", "/d", "/v:off", "/c",
				"chcp 65001>nul & \"C:\\tools\\%__LC_LITERAL_PERCENT__%USERNAME%__LC_LITERAL_PERCENT__%\\powershell.exe\" "
						+ "-NoLogo -NoProfile -Command -"),
				wrappedPercentPath);
	}

	@Test
	void customCmdShellUsesNativeIoCharsetWithoutChcpWrap() {
		List<String> bareCmd = List.of("cmd.exe");
		assertSame(bareCmd, ShellSessionManager.resolveWindowsLaunchCommand(bareCmd));
		assertFalse(ShellSessionManager.isPowerShellCommand(bareCmd));
		assertFalse(ShellSessionManager.usesPowerShellCompletionMarker(bareCmd));
		assertEquals(ShellSessionManager.windowsNativeIoCharset(),
				ShellSessionManager.processIoCharset(bareCmd));

		assertEquals(StandardCharsets.UTF_8,
				ShellSessionManager.processIoCharset(List.of("powershell.exe")));
		assertEquals(StandardCharsets.UTF_8,
				ShellSessionManager.processIoCharset(List.of("/bin/bash")));

		// cmd wrapping PowerShell still uses UTF-8 (PS path + chcp wrap).
		List<String> wrappedPs = Arrays.asList(
				"cmd.exe", "/d", "/c", "chcp 65001>nul & powershell.exe -Command -");
		assertEquals(StandardCharsets.UTF_8,
				ShellSessionManager.processIoCharset(wrappedPs));
	}

	@Test
	void joinWindowsCmdArgumentsQuotesEachElement() {
		String joined = ShellSessionManager.joinWindowsCmdArguments(Arrays.asList(
				"C:\\Program Files\\PowerShell\\7\\pwsh.exe",
				"-NoLogo",
				"-NoProfile",
				"-Command",
				"-"));
		assertEquals(
				"\"C:\\Program Files\\PowerShell\\7\\pwsh.exe\" -NoLogo -NoProfile -Command -",
				joined);
		assertFalse(joined.startsWith("C:\\Program "),
				"executable path with spaces must not be left unquoted after join");
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void customShellPathWithSpacesLaunchesUnderChcpWrapper() throws Exception {
		// Mimic C:\Program Files\...\pwsh.exe: copy powershell into a temp dir whose
		// name contains spaces so the chcp wrapper must quote the executable path.
		Path spacedDir = Files.createTempDirectory("shell Program Files ");
		Path spacedShell = spacedDir.resolve("powershell.exe");
		Path systemPowershell = Path.of(System.getenv("SystemRoot"),
				"System32", "WindowsPowerShell", "v1.0", "powershell.exe");
		Files.copy(systemPowershell, spacedShell, StandardCopyOption.REPLACE_EXISTING);

		Path workspace = Files.createTempDirectory("shell_session_spaced_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.shellCommand(List.of(spacedShell.toString()))
				.commandTimeout(10000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("spaced-shell-win").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"Write-Output 'SPACED_SHELL_OK'", cfg);
			assertFalse(result.isTimedOut(),
					() -> "spaced shell path should launch, output=" + result.getOutput());
			assertEquals(0, result.getExitCode());
			assertTrue(result.getOutput().contains("SPACED_SHELL_OK"),
					() -> "expected marker from custom shell, got: " + result.getOutput());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void customShellPathWithCmdMetacharactersLaunchesUnderChcpWrapper() throws Exception {
		// Path contains cmd statement separator '&' — must stay inside ArgvQuote quotes
		// so cmd.exe does not split the launch into two statements.
		Path metaDir = Files.createTempDirectory("shell&amp ");
		Path metaShell = metaDir.resolve("powershell.exe");
		Path systemPowershell = Path.of(System.getenv("SystemRoot"),
				"System32", "WindowsPowerShell", "v1.0", "powershell.exe");
		Files.copy(systemPowershell, metaShell, StandardCopyOption.REPLACE_EXISTING);

		Path workspace = Files.createTempDirectory("shell_session_meta_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.shellCommand(List.of(metaShell.toString()))
				.commandTimeout(10000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("meta-shell-win").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"Write-Output 'META_SHELL_OK'", cfg);
			assertFalse(result.isTimedOut(),
					() -> "metachar shell path should launch, output=" + result.getOutput());
			assertEquals(0, result.getExitCode());
			assertTrue(result.getOutput().contains("META_SHELL_OK"),
					() -> "expected marker from custom shell, got: " + result.getOutput());
		}
		finally {
			manager.cleanup(cfg);
		}
	}

    @Test
    void codePageMustPrecedePowerShellAndHaveAnExactValue() {
        assertFalse(ShellSessionManager.isUtf8CodePageConfigured(List.of("cmd.exe", "/c", "chcp 65001abc & powershell.exe")));
        assertFalse(ShellSessionManager.isUtf8CodePageConfigured(List.of("cmd.exe", "/c", "powershell.exe & chcp 65001")));
    }
@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@EnabledOnOs(OS.WINDOWS)
	void literalPercentShellPathLaunchesUnderChcpWrapper() throws Exception {
		// Path contains cmd statement separator '&' — must stay inside ArgvQuote quotes
		// so cmd.exe does not split the launch into two statements.
		Path metaDir = Files.createTempDirectory("shell%USERNAME% ");
		Path metaShell = metaDir.resolve("powershell.exe");
		Path systemPowershell = Path.of(System.getenv("SystemRoot"),
				"System32", "WindowsPowerShell", "v1.0", "powershell.exe");
		Files.copy(systemPowershell, metaShell, StandardCopyOption.REPLACE_EXISTING);

		Path workspace = Files.createTempDirectory("shell_session_meta_");
		ShellSessionManager manager = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.shellCommand(List.of(metaShell.toString()))
				.commandTimeout(10000)
				.build();
		RunnableConfig cfg = RunnableConfig.builder().threadId("percent-shell-win").build();
		manager.initialize(cfg);
		try {
			ShellSessionManager.CommandResult result = manager.executeCommand(
					"Write-Output 'META_SHELL_OK'", cfg);
			assertFalse(result.isTimedOut(),
					() -> "metachar shell path should launch, output=" + result.getOutput());
			assertEquals(0, result.getExitCode());
			assertTrue(result.getOutput().contains("META_SHELL_OK"),
					() -> "expected marker from custom shell, got: " + result.getOutput());
		}
		finally {
			manager.cleanup(cfg);
		}
	}
}
