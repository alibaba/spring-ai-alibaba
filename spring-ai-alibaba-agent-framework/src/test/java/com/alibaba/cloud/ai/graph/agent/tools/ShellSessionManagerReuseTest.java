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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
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

	// --- reflection helpers: the registry and the session are private by design ---

	@SuppressWarnings("unchecked")
	private static Map<String, Object> registry() throws Exception {
		Field field = ShellSessionManager.class.getDeclaredField("SESSION_REGISTRY");
		field.setAccessible(true);
		return (Map<String, Object>) field.get(null);
	}

	private static Object registeredSession(String threadId) throws Exception {
		Object entry = registry().get(threadId);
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
