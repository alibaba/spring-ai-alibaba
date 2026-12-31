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
package com.alibaba.cloud.ai.sandbox.tools.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.sandbox.spi.SandboxSession;
import com.alibaba.cloud.ai.sandbox.spi.SandboxType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@code index} is optional for {@code browser_tab_close}: without it the current tab is
 * closed. The tool must pass "no index" through instead of inventing one.
 */
class SaaBrowserTabCloserTest {

	@Test
	void missingIndexIsPassedThroughAsNull() throws Exception {
		RecordingTabCloser closer = new RecordingTabCloser();
		SaaBrowserTabCloser.TabCloseToolRequest request = new ObjectMapper().readValue("{}",
				SaaBrowserTabCloser.TabCloseToolRequest.class);

		closer.apply(request, new ToolContext(Map.of()));

		assertEquals(1, closer.indexes.size());
		assertNull(closer.indexes.get(0));
	}

	@Test
	void explicitIndexIsPassedThrough() throws Exception {
		RecordingTabCloser closer = new RecordingTabCloser();
		SaaBrowserTabCloser.TabCloseToolRequest request = new ObjectMapper().readValue("{\"index\":2}",
				SaaBrowserTabCloser.TabCloseToolRequest.class);

		closer.apply(request, new ToolContext(Map.of()));

		assertEquals(List.of(2), closer.indexes);
	}

	private static final class RecordingTabCloser extends SaaBrowserTabCloser {

		private final List<Integer> indexes = new ArrayList<>();

		RecordingTabCloser() {
			setSession(new SandboxSession() {
				@Override
				public SandboxType type() {
					return SandboxType.BROWSER;
				}

				@Override
				public String callTool(String name, Map<String, Object> arguments) {
					assertEquals("browser_tab_close", name);
					indexes.add((Integer) arguments.get("index"));
					return "closed";
				}

				@Override
				public Map<String, Object> addMcpServers(Map<String, Object> serverConfigs, boolean overwrite) {
					throw new UnsupportedOperationException();
				}

				@Override
				public Map<String, Object> listTools(String toolType) {
					throw new UnsupportedOperationException();
				}
			});
		}

	}

}
