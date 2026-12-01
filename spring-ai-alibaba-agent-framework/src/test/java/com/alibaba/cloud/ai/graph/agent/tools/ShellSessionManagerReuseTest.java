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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run that pauses for human review, is cancelled, or fails never reaches the
 * {@code afterAgent} cleanup, so the session stays in the global registry. The next turn
 * must reuse that live session instead of starting a second shell and replacing the
 * registry entry, which would leak the previous process for the lifetime of the JVM.
 */
class ShellSessionManagerReuseTest {

	@AfterEach
	void clearRegistry() {
		ShellSessionManager.clearSessionRegistry();
	}

	@Test
	void initializeReusesTheLiveSessionForTheSameThread() throws Exception {
		ShellSessionManager manager = ShellSessionManager.builder().build();
		RunnableConfig config = RunnableConfig.builder().threadId("reuse-session").build();

		manager.initialize(config);
		Object first = registeredSession("reuse-session");

		// Second turn without an afterAgent cleanup in between.
		manager.initialize(config);
		Object second = registeredSession("reuse-session");

		assertSame(first, second, "the live session must be reused, not replaced");
		assertTrue(isAlive(second));

		manager.cleanup(config);
		assertFalse(isAlive(second), "cleanup must stop the reused session");
	}

	@Test
	void initializeStartsANewSessionWhenThePreviousOneDied() throws Exception {
		ShellSessionManager manager = ShellSessionManager.builder().build();
		RunnableConfig config = RunnableConfig.builder().threadId("dead-session").build();

		manager.initialize(config);
		Object first = registeredSession("dead-session");
		stopSession(first);
		assertFalse(isAlive(first));

		manager.initialize(config);
		Object second = registeredSession("dead-session");

		assertNotSame(first, second, "a dead session cannot be reused");
		assertTrue(isAlive(second));

		manager.cleanup(config);
	}

	@Test
	void differentShellConfigurationsDoNotShareSessions(@TempDir Path workspaceA, @TempDir Path workspaceB) throws Exception {
		ShellSessionManager managerA = ShellSessionManager.builder().workspaceRoot(workspaceA).build();
		ShellSessionManager managerB = ShellSessionManager.builder().workspaceRoot(workspaceB).build();
		// Two branches of a ParallelAgent: same parent thread id, own RunnableConfig.
		RunnableConfig configA = RunnableConfig.builder().threadId("scoped-thread").build();
		RunnableConfig configB = RunnableConfig.builder().threadId("scoped-thread").build();

		managerA.initialize(configA);
		managerB.initialize(configB);

		assertEquals(2, registry().size(),
				"sessions of different shell tools must not replace each other");

		managerA.cleanup(configA);
		assertEquals(1, registry().size(),
				"cleanup must only remove the session of its own shell tool");

		managerB.cleanup(configB);
		assertEquals(0, registry().size());
	}

	@Test
	void concurrentInitializeCreatesOneSessionForTheSameKey() throws Exception {
		ShellSessionManager manager = ShellSessionManager.builder().build();
		RunnableConfig config = RunnableConfig.builder().threadId("concurrent-thread").build();
		long childrenBefore = ProcessHandle.current().children().count();
		int workers = 4;
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(workers);
		List<Thread> threads = new ArrayList<>();
		for (int i = 0; i < workers; i++) {
			Thread thread = new Thread(() -> {
				try {
					start.await();
					manager.initialize(config);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				finally {
					done.countDown();
				}
			});
			thread.start();
			threads.add(thread);
		}

		start.countDown();
		assertTrue(done.await(30, TimeUnit.SECONDS), "all workers must finish");
		for (Thread thread : threads) {
			thread.join(5000);
		}

		assertEquals(1, registry().size(),
				"concurrent initialize calls must not start more than one shell");
		assertEquals(1, ProcessHandle.current().children().count() - childrenBefore,
				"exactly one shell process must be running for the key");
		manager.cleanup(config);
	}

	@Test
	void contextSessionFromAnotherThreadIsNotReused() throws Exception {
		ShellSessionManager manager = ShellSessionManager.builder().build();
		RunnableConfig firstThread = RunnableConfig.builder().threadId("thread-a").build();
		manager.initialize(firstThread);
		Object sessionA = registeredSession("thread-a");

		// RunnableConfig.builder(config) shallow-copies the context, so the second run
		// carries the first thread's session unless ownership is checked.
		RunnableConfig secondThread = RunnableConfig.builder(firstThread).threadId("thread-b").build();
		manager.initialize(secondThread);
		Object sessionB = registeredSession("thread-b");

		assertNotSame(sessionA, sessionB, "a session owned by another thread must not be reused");
		assertTrue(isAlive(sessionB));
		assertEquals(2, registry().size());

		manager.cleanup(firstThread);
		assertFalse(isAlive(sessionA), "cleaning up the first thread stops its own session");
		assertTrue(isAlive(sessionB), "the second thread's session must stay alive");

		manager.cleanup(secondThread);
	}

	@Test
	void lockRegistryStaysBounded() throws Exception {
		Field field = ShellSessionManager.class.getDeclaredField("REGISTRY_LOCKS");
		field.setAccessible(true);
		Object locks = field.get(null);

		assertTrue(locks instanceof Object[] array && array.length == 64,
				"lock stripes must be a fixed-size array, not a map keyed by thread id");
	}

	@Test
	void environmentScopesAreUnambiguous(@TempDir Path workspace) throws Exception {
		// Both environments stringify to {A=1, B=2}; only length-prefixed encoding keeps
		// them apart.
		ShellSessionManager managerA = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.environment(Map.of("A", "1, B=2"))
				.build();
		ShellSessionManager managerB = ShellSessionManager.builder()
				.workspaceRoot(workspace)
				.environment(Map.of("A", "1", "B", "2"))
				.build();
		RunnableConfig configA = RunnableConfig.builder().threadId("env-scope").build();
		RunnableConfig configB = RunnableConfig.builder().threadId("env-scope").build();

		managerA.initialize(configA);
		managerB.initialize(configB);

		assertEquals(2, registry().size(),
				"environments that differ only by entry boundaries must not share a scope");

		managerA.cleanup(configA);
		managerB.cleanup(configB);
	}

	@Test
	void failedLaunchDoesNotLeakTheTemporaryWorkspace() throws Exception {
		ShellSessionManager manager = ShellSessionManager.builder()
				.shellCommand(List.of("definitely-not-a-real-shell-binary-xyz"))
				.build();
		RunnableConfig config = RunnableConfig.builder().threadId("failed-launch").build();

		assertThrows(RuntimeException.class, () -> manager.initialize(config));
		assertTrue(config.context().isEmpty(), "the context must not keep the temporary workspace");
		assertEquals(0, registry().size());
	}

	@Test
	void unthreadedRunOwnsTheSessionItCreates() throws Exception {
		ShellSessionManager manager = ShellSessionManager.builder().build();
		RunnableConfig threaded = RunnableConfig.builder().threadId("threaded-owner").build();
		manager.initialize(threaded);
		Object threadedSession = contextSession(threaded);

		// The derived config copies the context, ownership token included, but has no
		// thread id of its own to look the session up again.
		RunnableConfig unthreaded = RunnableConfig.builder(threaded).threadId(null).build();
		manager.initialize(unthreaded);

		Object unthreadedSession = contextSession(unthreaded);
		assertNotSame(threadedSession, unthreadedSession,
				"a run without a thread id must not adopt the threaded session");

		manager.cleanup(unthreaded);
		assertFalse(isAlive(unthreadedSession), "cleanup must stop the session it created");
		assertTrue(isAlive(threadedSession), "the threaded session must stay alive");

		manager.cleanup(threaded);
	}

	@Test
	void temporaryWorkspaceDoesNotShareTheScopeOfAnExplicitPathOfThatName() {
		// On Unix a directory may legitimately be named <temporary-workspace>, which is
		// exactly the sentinel the scope used to substitute for an absent workspace root.
		String temporary = ShellSessionManager.computeScope(null, List.of("/bin/sh"), List.of(), Map.of());
		String explicit = ShellSessionManager.computeScope("<temporary-workspace>", List.of("/bin/sh"), List.of(),
				Map.of());

		assertNotEquals(temporary, explicit,
				"an absent workspace root must not hash like a real path of the same name");
	}

	// --- reflection helpers: the registry and the session are private by design ---

	private static Object contextSession(RunnableConfig config) {
		return config.context().get("_SHELL_SESSION_");
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> registry() throws Exception {
		Field field = ShellSessionManager.class.getDeclaredField("SESSION_REGISTRY");
		field.setAccessible(true);
		return (Map<String, Object>) field.get(null);
	}

	private static Object registeredSession(String threadId) throws Exception {
		String suffix = ":" + threadId;
		Object entry = registry().entrySet().stream()
				.filter(candidate -> candidate.getKey().equals(threadId) || candidate.getKey().endsWith(suffix))
				.map(Map.Entry::getValue)
				.findFirst()
				.orElseThrow(() -> new IllegalStateException("No session registered for " + threadId));
		Method session = entry.getClass().getDeclaredMethod("session");
		session.setAccessible(true);
		return session.invoke(entry);
	}

	private static boolean isAlive(Object session) throws Exception {
		Field field = session.getClass().getDeclaredField("process");
		field.setAccessible(true);
		Process process = (Process) field.get(session);
		return process != null && process.isAlive();
	}

	private static void stopSession(Object session) throws Exception {
		Method method = session.getClass().getDeclaredMethod("stop", long.class);
		method.setAccessible(true);
		method.invoke(session, 3000L);
	}

}
