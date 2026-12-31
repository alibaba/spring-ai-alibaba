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

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
	 * Parallel tool calls of a thread that has no session yet must start one shell
	 * between them. Each started session is registered under the same threadId, so
	 * cleanup would stop only the last one and leave the others running.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void concurrentFirstUseOfAThreadStartsOneSession() throws Exception {
		sessionManager = createSessionManager();
		long shellsBefore = liveChildProcesses();

		int calls = 4;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(calls);
		try {
			List<Future<ShellSessionManager.CommandResult>> results = new ArrayList<>();
			for (int i = 0; i < calls; i++) {
				RunnableConfig callConfig = RunnableConfig.builder().threadId(threadId).build();
				results.add(executor.submit(() -> {
					start.await();
					return sessionManager.executeCommand("echo hi", callConfig);
				}));
			}
			start.countDown();
			for (Future<ShellSessionManager.CommandResult> result : results) {
				assertFalse(result.get(30, TimeUnit.SECONDS).isTimedOut());
			}
		}
		catch (ExecutionException e) {
			throw (e.getCause() instanceof Exception exception) ? exception : e;
		}
		finally {
			executor.shutdownNow();
		}

		assertEquals(shellsBefore + 1, liveChildProcesses(), "shells started for the thread");

		ShellSessionManager.releaseSession(threadId);

		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (liveChildProcesses() > shellsBefore && System.nanoTime() < deadline) {
			Thread.sleep(50);
		}
		assertEquals(shellsBefore, liveChildProcesses(), "shells left after the session was released");
		assertFalse(ShellSessionManager.isSessionInRegistry(threadId));
	}

	/**
	 * A command still running when its thread's session is released ends without
	 * restarting the shell, before its timeout: nothing would stop a new shell.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void commandTimingOutAfterReleaseDoesNotRestartTheShell() throws Exception {
		sessionManager = ShellSessionManager.builder()
				.workspaceRoot(tempDir)
				.commandTimeout(30000)
				.terminationTimeout(1000)
				.build();
		long shellsBefore = liveChildProcesses();
		String command = isWindows() ? "New-Item -ItemType File running | Out-Null; Start-Sleep -Seconds 30"
				: "touch running; sleep 30";

		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<ShellSessionManager.CommandResult> result = executor.submit(() -> sessionManager
				.executeCommand(command, RunnableConfig.builder().threadId(threadId).build()));
			awaitFile(tempDir.resolve("running"));

			ShellSessionManager.releaseSession(threadId);

			ShellSessionManager.CommandResult ended = result.get(20, TimeUnit.SECONDS);
			assertFalse(ended.isTimedOut());
			assertFalse(ended.isSuccess());
			assertFalse(ended.isSessionRestarted());
		}
		finally {
			executor.shutdownNow();
		}

		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (liveChildProcesses() > shellsBefore && System.nanoTime() < deadline) {
			Thread.sleep(50);
		}
		assertEquals(shellsBefore, liveChildProcesses(), "shells left after the command timed out");
		config = null; // Prevent tearDown cleanup
	}

	/**
	 * A session started on first use is published only after its startup commands ran,
	 * so that a parallel tool call of the thread cannot run a command before them.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void sessionIsPublishedOnlyAfterItsStartupCommands() throws Exception {
		boolean windows = isWindows();
		sessionManager = ShellSessionManager.builder()
				.workspaceRoot(tempDir)
				.commandTimeout(10000)
				.startupTimeout(10000)
				.terminationTimeout(5000)
				.addStartupCommand(windows ? "New-Item -ItemType File starting | Out-Null" : "touch starting")
				.addStartupCommand(windows ? "Start-Sleep -Milliseconds 1000" : "sleep 1")
				.addStartupCommand(windows ? "$env:LC_READY = 'yes'" : "export LC_READY=yes")
				.build();
		String readReady = windows ? "Write-Output \"ready=$env:LC_READY\"" : "echo \"ready=$LC_READY\"";

		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<ShellSessionManager.CommandResult> first = executor.submit(() -> sessionManager
				.executeCommand(readReady, RunnableConfig.builder().threadId(threadId).build()));
			awaitFile(tempDir.resolve("starting"));

			assertFalse(ShellSessionManager.isSessionInRegistry(threadId),
					"session registered before its startup commands ran");
			Future<ShellSessionManager.CommandResult> second = executor.submit(() -> sessionManager
				.executeCommand(readReady, RunnableConfig.builder().threadId(threadId).build()));

			assertTrue(first.get(30, TimeUnit.SECONDS).getOutput().contains("ready=yes"));
			assertTrue(second.get(30, TimeUnit.SECONDS).getOutput().contains("ready=yes"));
		}
		finally {
			executor.shutdownNow();
		}
	}

	/**
	 * A thread can be released while its session still runs the startup commands, for
	 * example when a parallel tool call timed out. The session that the start publishes
	 * afterwards must be stopped too, since no one else will.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void releaseDuringStartupStopsTheSessionTheStartPublishes() throws Exception {
		boolean windows = isWindows();
		sessionManager = ShellSessionManager.builder()
				.workspaceRoot(tempDir)
				.commandTimeout(3000)
				.startupTimeout(10000)
				.terminationTimeout(1000)
				.addStartupCommand(windows ? "New-Item -ItemType File starting | Out-Null" : "touch starting")
				.addStartupCommand(windows ? "Start-Sleep -Milliseconds 1000" : "sleep 1")
				.build();
		long shellsBefore = liveChildProcesses();

		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<ShellSessionManager.CommandResult> command = executor.submit(() -> sessionManager
				.executeCommand("echo hi", RunnableConfig.builder().threadId(threadId).build()));
			awaitFile(tempDir.resolve("starting"));

			ShellSessionManager.releaseSession(threadId);

			try {
				command.get(30, TimeUnit.SECONDS);
			}
			catch (ExecutionException e) {
				// The session may be stopped before the command runs on it.
			}
		}
		finally {
			executor.shutdownNow();
		}

		assertFalse(ShellSessionManager.isSessionInRegistry(threadId), "session registered after release");
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (liveChildProcesses() > shellsBefore && System.nanoTime() < deadline) {
			Thread.sleep(50);
		}
		assertEquals(shellsBefore, liveChildProcesses(), "shells left after release");
		config = null; // Prevent tearDown cleanup
	}

	/**
	 * A tool call can still be queued on a saturated executor when its task times out
	 * and releases the thread: the thread has no session and no start in flight yet, so
	 * the release finds nothing to stop. The call must fail when it runs afterwards,
	 * instead of starting a shell that nothing would stop.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void callQueuedUntilAfterReleaseStartsNoShell() throws Exception {
		sessionManager = createSessionManager();
		long shellsBefore = liveChildProcesses();
		ShellSessionManager.prepareForRelease(config);
		// A run hands each tool call a copy of the config it was started with.
		RunnableConfig callConfig = RunnableConfig.builder(config).build();

		CountDownLatch workerBusy = new CountDownLatch(1);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		Throwable failure = null;
		try {
			executor.submit(() -> {
				workerBusy.await();
				return null;
			});
			Future<ShellSessionManager.CommandResult> lateCall = executor
				.submit(() -> sessionManager.executeCommand("echo hi", callConfig));

			// The task gives up on the queued call and releases its thread.
			ShellSessionManager.releaseSession(config);
			workerBusy.countDown();

			try {
				lateCall.get(30, TimeUnit.SECONDS);
			}
			catch (ExecutionException e) {
				failure = e.getCause();
			}
		}
		finally {
			workerBusy.countDown();
			executor.shutdownNow();
		}

		assertFalse(ShellSessionManager.isSessionInRegistry(threadId), "session registered for a released thread");
		assertEquals(shellsBefore, liveChildProcesses(), "shells started for a released thread");
		assertInstanceOf(IllegalStateException.class, failure, "the late call must fail");
		assertTrue(failure.getMessage().contains("was released"), failure.getMessage());
	}

	/**
	 * Only a release keeps a thread from starting its shell: a run whose config was
	 * prepared for a release starts one on first use, and so does a later run on the
	 * threadId of a released run, as a HITL resume with a config of its own would.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void onlyTheReleasedRunIsKeptFromStartingAShell() {
		sessionManager = createSessionManager();
		ShellSessionManager.prepareForRelease(config);

		assertTrue(sessionManager.executeCommand("echo hi", RunnableConfig.builder(config).build()).isSuccess());
		assertTrue(ShellSessionManager.isSessionInRegistry(threadId), "prepared thread did not start its shell");

		ShellSessionManager.releaseSession(config);
		assertFalse(ShellSessionManager.isSessionInRegistry(threadId));
		assertThrows(IllegalStateException.class,
				() -> sessionManager.executeCommand("echo hi", RunnableConfig.builder(config).build()));

		config = RunnableConfig.builder().threadId(threadId).build();
		assertTrue(sessionManager.executeCommand("echo hi", config).isSuccess());
		assertTrue(ShellSessionManager.isSessionInRegistry(threadId), "later run did not start its shell");
	}

	/**
	 * A later run can reuse the threadId of a released run with a config of its own. A
	 * shell call of the released run that was still queued then must fail, instead of
	 * running its command in the session of the later run.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void callQueuedUntilALaterRunReusedTheThreadDoesNotRunInItsSession() throws Exception {
		sessionManager = createSessionManager();
		ShellSessionManager.prepareForRelease(config);
		// A run hands each tool call a copy of the config it was started with.
		RunnableConfig callConfig = RunnableConfig.builder(config).build();
		RunnableConfig laterRun = RunnableConfig.builder().threadId(threadId).build();

		CountDownLatch workerBusy = new CountDownLatch(1);
		ExecutorService executor = Executors.newSingleThreadExecutor();
		Throwable failure = null;
		try {
			executor.submit(() -> {
				workerBusy.await();
				return null;
			});
			Future<ShellSessionManager.CommandResult> lateCall = executor
				.submit(() -> sessionManager.executeCommand(setOwner("released"), callConfig));

			// The task gives up on the queued call and releases its thread, and the later
			// run starts its session before the executor gets to the call.
			ShellSessionManager.releaseSession(config);
			assertTrue(sessionManager.executeCommand(setOwner("later"), laterRun).isSuccess());
			workerBusy.countDown();

			try {
				lateCall.get(30, TimeUnit.SECONDS);
			}
			catch (ExecutionException e) {
				failure = e.getCause();
			}
		}
		finally {
			workerBusy.countDown();
			executor.shutdownNow();
		}
		config = laterRun; // tearDown stops the session of the later run

		assertInstanceOf(IllegalStateException.class, failure, "the late call must fail");
		assertTrue(failure.getMessage().contains("was released"), failure.getMessage());
		assertTrue(sessionManager.executeCommand(readOwner(), laterRun).getOutput().contains("owner=later"),
				"the late call ran in the session of the later run");
	}

	/**
	 * A restart asked for by a released run must fail too: on a threadId that a later
	 * run reused, it would restart the shell of the later run and drop its state. The
	 * run itself can restart its shell until it is released, and so can the later run.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void restartLeftOverFromAReleasedRunDoesNotRestartTheShellOfALaterRun() {
		sessionManager = createSessionManager();
		ShellSessionManager.prepareForRelease(config);
		assertTrue(sessionManager.executeCommand("echo hi", RunnableConfig.builder(config).build()).isSuccess());
		sessionManager.restartSession(RunnableConfig.builder(config).build());
		RunnableConfig lateCall = RunnableConfig.builder(config).build();

		ShellSessionManager.releaseSession(config);
		RunnableConfig laterRun = RunnableConfig.builder().threadId(threadId).build();
		config = laterRun; // tearDown stops the session of the later run
		assertTrue(sessionManager.executeCommand(setOwner("later"), laterRun).isSuccess());

		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> sessionManager.restartSession(lateCall));
		assertTrue(failure.getMessage().contains("was released"), failure.getMessage());
		assertTrue(sessionManager.executeCommand(readOwner(), laterRun).getOutput().contains("owner=later"),
				"the shell of the later run was restarted");

		sessionManager.restartSession(laterRun);
		assertTrue(sessionManager.executeCommand("echo hi", laterRun).isSuccess());
	}

	/**
	 * A cleanup with the config of a released run must leave the session of a later run
	 * on the same threadId alone, whether that config holds no session (a call that
	 * never ran) or the closed session of its own run.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void cleanupLeftOverFromAReleasedRunLeavesTheSessionOfALaterRun() {
		sessionManager = createSessionManager();
		ShellSessionManager.prepareForRelease(config);
		RunnableConfig neverRan = RunnableConfig.builder(config).build();
		RunnableConfig ranBefore = RunnableConfig.builder(config).build();
		assertTrue(sessionManager.executeCommand("echo hi", ranBefore).isSuccess());
		assertNotNull(ranBefore.context().get(SESSION_INSTANCE_CONTEXT_KEY));

		ShellSessionManager.releaseSession(config);
		RunnableConfig laterRun = RunnableConfig.builder().threadId(threadId).build();
		config = laterRun; // tearDown stops the session of the later run
		assertTrue(sessionManager.executeCommand(setOwner("later"), laterRun).isSuccess());

		sessionManager.cleanup(ranBefore);
		assertTrue(ShellSessionManager.isSessionInRegistry(threadId),
				"cleanup with a config holding the released session unregistered the later run");
		sessionManager.cleanup(neverRan);
		assertTrue(ShellSessionManager.isSessionInRegistry(threadId),
				"cleanup with a config holding no session unregistered the later run");
		assertTrue(sessionManager.executeCommand(readOwner(), laterRun).getOutput().contains("owner=later"),
				"the session of the later run was stopped");
	}

	/**
	 * Cleanup with a released config still stops and unregisters the session that the
	 * config itself holds.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void cleanupWithAReleasedConfigStillStopsItsOwnSession() throws Exception {
		sessionManager = createSessionManager();
		List<ProcessHandle> shellsBefore = ProcessHandle.current().children().toList();
		ShellSessionManager.prepareForRelease(config);
		ShellSessionManager.releaseSession(config);
		sessionManager.initialize(config);
		assertTrue(ShellSessionManager.isSessionInRegistry(threadId));
		List<ProcessHandle> shells = ProcessHandle.current()
			.children()
			.filter(shell -> !shellsBefore.contains(shell))
			.toList();
		assertEquals(1, shells.size(), "shells started by initialize");

		sessionManager.cleanup(config);

		assertFalse(ShellSessionManager.isSessionInRegistry(threadId));
		assertNull(config.context().get(SESSION_INSTANCE_CONTEXT_KEY));
		shells.get(0).onExit().get(10, TimeUnit.SECONDS);
	}

	/**
	 * A session whose startup fails is never published, so cleanup cannot find it. The
	 * shutdown commands must still run on it before it is closed, to remove what the
	 * startup commands that succeeded created.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void failedStartupStillRunsTheShutdownCommands() throws Exception {
		boolean windows = isWindows();
		sessionManager = ShellSessionManager.builder()
				.workspaceRoot(tempDir)
				.commandTimeout(10000)
				.startupTimeout(10000)
				.terminationTimeout(5000)
				.addStartupCommand(windows ? "New-Item -ItemType File resource | Out-Null" : "touch resource")
				// Fails with a non-zero exit code but leaves the shell running.
				.addStartupCommand(windows ? "cmd.exe /c \"exit /b 3\"" : "false")
				// Moving the resource aside shows both that it was created and that this ran.
				.addShutdownCommand(windows ? "Move-Item resource released" : "mv resource released")
				.build();
		long shellsBefore = liveChildProcesses();

		assertThrows(RuntimeException.class, () -> sessionManager.initialize(config));

		assertTrue(Files.exists(tempDir.resolve("released")), "shutdown command did not run");
		assertFalse(Files.exists(tempDir.resolve("resource")), "resource left behind");
		assertNull(config.context().get(SESSION_INSTANCE_CONTEXT_KEY), "failed session published in the context");
		assertFalse(ShellSessionManager.isSessionInRegistry(threadId), "failed session published in the registry");
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (liveChildProcesses() > shellsBefore && System.nanoTime() < deadline) {
			Thread.sleep(50);
		}
		assertEquals(shellsBefore, liveChildProcesses(), "shells left after the failed startup");
	}

	/**
	 * A released thread is discarded, so nothing its shell started may outlive it: here a
	 * command that is still running, and the process that command started.
	 */
	@Test
	@Timeout(value = 90, unit = TimeUnit.SECONDS)
	void releaseStopsTheProcessesOfACommandStillRunning() throws Exception {
		ProcessHandle shell = startShell(30000);
		Set<ProcessHandle> before = shell.descendants().collect(Collectors.toSet());
		Running<ShellSessionManager.CommandResult> call = startCall("running call", longCommand(), config);
		List<ProcessHandle> started = awaitDescendants(shell, before, 2);
		try {
			ShellSessionManager.releaseSession(threadId);

			assertExited(started);
		}
		finally {
			started.forEach(ProcessHandle::destroyForcibly);
			call.thread().interrupt();
		}
	}

	/**
	 * A command that times out gets its shell restarted, which stops only the old shell.
	 * The release stops what that shell left running as well.
	 */
	@Test
	@Timeout(value = 90, unit = TimeUnit.SECONDS)
	void releaseStopsTheProcessesOfACommandThatTimedOutEarlier() throws Exception {
		ProcessHandle shell = startShell(5000);
		Set<ProcessHandle> before = shell.descendants().collect(Collectors.toSet());
		Running<ShellSessionManager.CommandResult> call = startCall("timed-out call", longCommand(), config);
		List<ProcessHandle> started = awaitDescendants(shell, before, 2);
		try {
			assertTrue(resultOf(call).isTimedOut());

			ShellSessionManager.releaseSession(threadId);

			assertExited(started);
		}
		finally {
			started.forEach(ProcessHandle::destroyForcibly);
		}
	}

	/**
	 * A session whose startup fails is never registered, so the release cannot find it.
	 * What its startup commands left running is stopped when the start fails.
	 */
	@Test
	@Timeout(value = 90, unit = TimeUnit.SECONDS)
	void failedStartupStopsTheProcessesOfItsCommands() throws Exception {
		sessionManager = ShellSessionManager.builder()
				.workspaceRoot(tempDir)
				.startupTimeout(10000)
				.terminationTimeout(1000)
				.addStartupCommand(longCommand())
				.build();
		ShellSessionManager.prepareForRelease(config);
		Set<ProcessHandle> before = ProcessHandle.current().children().collect(Collectors.toSet());
		Running<ShellSessionManager.CommandResult> call = startCall("first call", "echo hello", config);
		List<ProcessHandle> started = awaitGrandchild(before);
		try {
			ExecutionException failure = assertThrows(ExecutionException.class,
					() -> call.result().get(60, TimeUnit.SECONDS));
			assertEquals("Failed to initialize shell session", failure.getCause().getMessage());
			ShellSessionManager.releaseSession(config);

			assertExited(started);
		}
		finally {
			started.forEach(ProcessHandle::destroyForcibly);
		}
	}

	/** A background job does not keep the shell from exiting, so it is not stopped with it. */
	@Test
	@Timeout(value = 90, unit = TimeUnit.SECONDS)
	void releaseStopsABackgroundJob() throws Exception {
		ProcessHandle shell = startShell(30000);
		Set<ProcessHandle> before = shell.descendants().collect(Collectors.toSet());
		assertFalse(sessionManager.executeCommand(isWindows()
				? "Start-Process -NoNewWindow ping.exe -ArgumentList '-n','60','127.0.0.1'" : "sleep 60 &", config)
			.isTimedOut());
		List<ProcessHandle> started = awaitDescendants(shell, before, 1);
		try {
			ShellSessionManager.releaseSession(threadId);

			assertExited(started);
		}
		finally {
			started.forEach(ProcessHandle::destroyForcibly);
		}
	}

	/**
	 * A call of a released run can pass the release check of executeCommand just before
	 * the release, and reach the start lock of the thread only once a later run on the
	 * same threadId holds it to start its shell. Rejecting the late call must leave that
	 * lock to the later run: its calls waiting for the start run in the session it starts.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	// The startup gate of this test has only been exercised on Windows.
	@EnabledOnOs(OS.WINDOWS)
	void lateCallRejectedAtTheStartLockOfALaterRunLeavesTheLockToThatRun() throws Exception {
		try (ServerSocket gate = openGate()) {
			sessionManager = gatedBuilder(gate).commandTimeout(10000).addStartupCommand(setOwner("later")).build();
			RunnableConfig releasedRun = config;
			ShellSessionManager.prepareForRelease(releasedRun);
			RunnableConfig laterRun = RunnableConfig.builder().threadId(threadId).build();
			config = laterRun; // tearDown stops the session of the later run

			Running<ShellSessionManager.CommandResult> starter = startCall("starter", readOwner(),
					RunnableConfig.builder(laterRun).build());
			try (Socket startup = gate.accept()) {
				// The starter holds the start lock until its startup command passes the gate.
				// The late call queues for the lock between two calls of the later run, so
				// that waking the waiters in arrival order or in reverse lets it in before one.
				Running<ShellSessionManager.CommandResult> waitingFirst = startCall("waiting-first", readOwner(),
						RunnableConfig.builder(laterRun).build());
				awaitBlockedBy(waitingFirst, starter);
				Running<ShellSessionManager.CommandResult> lateCall = startCall("late-call", setOwner("released"),
						RunnableConfig.builder(releasedRun).build());
				awaitBlockedBy(lateCall, starter);
				Running<ShellSessionManager.CommandResult> waitingLast = startCall("waiting-last", readOwner(),
						RunnableConfig.builder(laterRun).build());
				awaitBlockedBy(waitingLast, starter);

				// The release of the late call's run came after the call passed the release
				// check and before the later run took the lock, so its lookup of the threadId
				// found nothing to stop. Only the flag of that release is set here, through a
				// copy of the config without the threadId: the lookup would now find the start
				// of the later run.
				ShellSessionManager.releaseSession(RunnableConfig.builder(releasedRun).threadId(null).build());
				passGate(startup);

				assertTrue(resultOf(starter).getOutput().contains("owner=later"));
				assertTrue(resultOf(waitingFirst).getOutput().contains("owner=later"),
						"a call of the later run did not run in the session of its start");
				assertTrue(resultOf(waitingLast).getOutput().contains("owner=later"),
						"a call of the later run did not run in the session of its start");
				ExecutionException failure = assertThrows(ExecutionException.class,
						() -> lateCall.result().get(30, TimeUnit.SECONDS));
				assertInstanceOf(IllegalStateException.class, failure.getCause(), "the late call must fail");
				assertTrue(failure.getCause().getMessage().contains("was released"), failure.getCause().getMessage());
			}
		}
		assertTrue(ShellSessionManager.isSessionInRegistry(threadId), "the session of the later run was unregistered");
	}

	/**
	 * A late call can also wait for the start lock of a start of its own run that the
	 * release waits for too. The call fails, and the release stops the session that the
	 * start publishes, whichever of the two gets the lock first.
	 */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	// The startup gate of this test has only been exercised on Windows.
	@EnabledOnOs(OS.WINDOWS)
	void lateCallWaitingForAStartOfItsOwnRunFailsAndTheReleaseStopsTheSession() throws Exception {
		List<ProcessHandle> shellsBefore = ProcessHandle.current().children().toList();
		RunnableConfig run = config;
		config = null; // The release stops the session; prevent tearDown cleanup
		try (ServerSocket gate = openGate()) {
			sessionManager = gatedBuilder(gate).commandTimeout(3000).build();
			ShellSessionManager.prepareForRelease(run);

			Running<ShellSessionManager.CommandResult> starter = startCall("starter", "echo hi",
					RunnableConfig.builder(run).build());
			try (Socket startup = gate.accept()) {
				List<ProcessHandle> shells = ProcessHandle.current()
					.children()
					.filter(shell -> !shellsBefore.contains(shell))
					.toList();
				assertEquals(1, shells.size(), "shells started for the thread");
				Running<ShellSessionManager.CommandResult> lateCall = startCall("late-call", "echo hi",
						RunnableConfig.builder(run).build());
				awaitBlockedBy(lateCall, starter);
				// The release sets the flag of the run, finds the start in flight and waits for it.
				Running<Void> release = startOnThread("release", () -> {
					ShellSessionManager.releaseSession(run);
					return null;
				});
				awaitBlockedBy(release, starter);
				passGate(startup);

				resultOf(release);
				ExecutionException failure = assertThrows(ExecutionException.class,
						() -> lateCall.result().get(30, TimeUnit.SECONDS));
				assertInstanceOf(IllegalStateException.class, failure.getCause(), "the late call must fail");
				try {
					starter.result().get(30, TimeUnit.SECONDS);
				}
				catch (ExecutionException e) {
					// The session may be stopped before the command runs on it.
				}
				assertFalse(ShellSessionManager.isSessionInRegistry(threadId), "session registered after release");
				shells.get(0).onExit().get(10, TimeUnit.SECONDS);
			}
		}
	}

	/**
	 * A session manager whose first startup command waits at the gate, so that the call
	 * starting the session holds the start lock of the thread until the test passes it.
	 */
	private ShellSessionManager.Builder gatedBuilder(ServerSocket gate) {
		ShellSessionManager.Builder builder = ShellSessionManager.builder()
				.workspaceRoot(tempDir)
				.startupTimeout(30000)
				.terminationTimeout(5000)
				.addStartupCommand(awaitGate(gate.getLocalPort()));
		if (!isWindows()) {
			// The gate command reads from /dev/tcp, which bash provides and zsh does not.
			builder.shellCommand(List.of("/bin/bash"));
		}
		return builder;
	}

	private static ServerSocket openGate() throws IOException {
		ServerSocket gate = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
		gate.setSoTimeout(30000);
		return gate;
	}

	/** A command that waits until the test writes a byte to the connection it opens to the gate. */
	private static String awaitGate(int port) {
		return isWindows()
				? "$gate = New-Object System.Net.Sockets.TcpClient('127.0.0.1', " + port + "); "
						+ "[void]$gate.GetStream().ReadByte(); $gate.Close()"
				: "read -r -n 1 _ < /dev/tcp/127.0.0.1/" + port;
	}

	private static void passGate(Socket startup) throws IOException {
		startup.getOutputStream().write('g');
		startup.getOutputStream().flush();
	}

	/** Work running on a thread of its own, so that the test can see it wait for a lock. */
	private record Running<T>(Thread thread, FutureTask<T> result) {
	}

	private static <T> Running<T> startOnThread(String name, Callable<T> work) {
		FutureTask<T> result = new FutureTask<>(work);
		Thread thread = new Thread(result, name);
		thread.setDaemon(true);
		thread.start();
		return new Running<>(thread, result);
	}

	private Running<ShellSessionManager.CommandResult> startCall(String name, String command,
			RunnableConfig callConfig) {
		ShellSessionManager manager = sessionManager;
		return startOnThread(name, () -> manager.executeCommand(command, callConfig));
	}

	/** Waits until the waiter is blocked on a monitor that the owner holds. */
	private static void awaitBlockedBy(Running<?> waiter, Running<?> owner) {
		ThreadMXBean threads = ManagementFactory.getThreadMXBean();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (true) {
			if (waiter.thread().getState() == Thread.State.BLOCKED) {
				ThreadInfo info = threads.getThreadInfo(waiter.thread().getId());
				if (info != null && info.getLockOwnerId() == owner.thread().getId()) {
					return;
				}
			}
			assertFalse(waiter.result().isDone(), () -> waiter.thread().getName() + " ended instead of waiting");
			assertTrue(System.nanoTime() < deadline,
					() -> waiter.thread().getName() + " did not wait for a lock of " + owner.thread().getName());
			Thread.onSpinWait();
		}
	}

	private static <T> T resultOf(Running<T> running) throws Exception {
		try {
			return running.result().get(30, TimeUnit.SECONDS);
		}
		catch (ExecutionException e) {
			throw new AssertionError(running.thread().getName() + " failed: " + e.getCause(), e.getCause());
		}
	}

	private static boolean isWindows() {
		return System.getProperty("os.name").toLowerCase().contains("win");
	}

	/** A command that marks the shell it runs in, to tell whose session ran it. */
	private static String setOwner(String owner) {
		return isWindows() ? "$env:LC_OWNER = '" + owner + "'" : "export LC_OWNER=" + owner;
	}

	private static String readOwner() {
		return isWindows() ? "Write-Output \"owner=$env:LC_OWNER\"" : "echo \"owner=$LC_OWNER\"";
	}

	private static void awaitFile(Path file) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (!Files.exists(file) && System.nanoTime() < deadline) {
			Thread.sleep(20);
		}
		assertTrue(Files.exists(file), () -> file + " was not created");
	}

	/** Starts the session of {@link #config} and returns its shell, ready for a command. */
	private ProcessHandle startShell(long commandTimeout) {
		sessionManager = ShellSessionManager.builder()
				.workspaceRoot(tempDir)
				.commandTimeout(commandTimeout)
				.startupTimeout(30000)
				.terminationTimeout(1000)
				.addStartupCommand("echo ready")
				.build();
		Set<ProcessHandle> before = ProcessHandle.current().children().collect(Collectors.toSet());
		sessionManager.initialize(config);
		List<ProcessHandle> shells = ProcessHandle.current()
			.children()
			.filter(child -> !before.contains(child))
			.toList();
		assertEquals(1, shells.size(), "shells started");
		return shells.get(0);
	}

	/** A command that runs for a minute in a process that the command's own process starts. */
	private static String longCommand() {
		return isWindows() ? "cmd.exe /c \"ping -n 60 127.0.0.1 > nul\"" : "sh -c 'sleep 60; true'";
	}

	private static List<ProcessHandle> awaitDescendants(ProcessHandle shell, Set<ProcessHandle> before, int count)
			throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		List<ProcessHandle> started;
		do {
			Thread.sleep(20);
			started = shell.descendants().filter(process -> !before.contains(process)).toList();
		}
		while (started.size() < count && System.nanoTime() < deadline);
		assertEquals(count, started.size(), "processes started by the command");
		return started;
	}

	/**
	 * Waits until a process started by a new shell has started one itself, and returns
	 * everything that shell started.
	 */
	private static List<ProcessHandle> awaitGrandchild(Set<ProcessHandle> before) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (System.nanoTime() < deadline) {
			for (ProcessHandle shell : ProcessHandle.current().children().toList()) {
				if (!before.contains(shell) && shell.children().anyMatch(child -> child.children().count() > 0)) {
					return shell.descendants().toList();
				}
			}
			Thread.sleep(20);
		}
		throw new AssertionError("the command did not start its processes");
	}

	private static void assertExited(List<ProcessHandle> processes) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (processes.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) {
			Thread.sleep(20);
		}
		assertEquals(List.of(), processes.stream().filter(ProcessHandle::isAlive).toList(),
				"processes left after the release");
	}

	private static long liveChildProcesses() {
		return ProcessHandle.current().children().filter(ProcessHandle::isAlive).count();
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
}
