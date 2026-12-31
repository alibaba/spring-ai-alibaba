/*
 * Copyright 2024-2026 the original author or authors.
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

package com.alibaba.cloud.ai.sandbox.runtime;

import com.alibaba.cloud.ai.sandbox.spi.SandboxType;
import io.agentscope.runtime.sandbox.manager.ManagerConfig;
import io.agentscope.runtime.sandbox.manager.SandboxService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RuntimeSandboxBackendTest {

	@Test
	void wrappedBackendRequiresStartAndCleanupClosesOnce() {
		RecordingService service = new RecordingService();
		RuntimeSandboxBackend backend = new RuntimeSandboxBackend(service, true);

		assertThrows(IllegalStateException.class, () -> backend.open("user", "session", SandboxType.BASE));

		backend.start();
		backend.start();
		assertEquals(1, service.starts);

		backend.cleanup();
		backend.cleanup();
		assertEquals(1, service.cleanups);

		assertThrows(IllegalStateException.class, backend::start);
		assertThrows(IllegalStateException.class, () -> backend.open("user", "session", SandboxType.BASE));
	}

	@Test
	void nonOwningBackendDoesNotCleanupService() {
		RecordingService service = new RecordingService();
		RuntimeSandboxBackend backend = new RuntimeSandboxBackend(service, false);

		backend.start();
		backend.cleanup();

		assertEquals(0, service.cleanups);
		assertThrows(IllegalStateException.class, () -> backend.open("user", "session", SandboxType.BASE));
	}

	private static final class RecordingService extends SandboxService {

		private int starts;

		private int cleanups;

		private RecordingService() {
			super(ManagerConfig.builder().build());
		}

		@Override
		public void start() {
			this.starts++;
		}

		@Override
		public void cleanupAllSandboxes() {
			this.cleanups++;
		}

	}

}
