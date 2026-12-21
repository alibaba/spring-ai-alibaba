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

package com.alibaba.cloud.ai.sandbox.spi;

import com.alibaba.cloud.ai.sandbox.tools.base.SaaBasePythonRunner;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileEditor;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileReader;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileSearcher;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxToolArgumentTest {

	@Test
	void forwardsWireNameAndArgumentsToSession() {
		RecordingSession session = new RecordingSession();
		SaaFsFileReader reader = new SaaFsFileReader();
		reader.setSession(session);

		SaaFsFileReader.ReadFileToolResponse response = reader.apply(
				new SaaFsFileReader.ReadFileToolRequest("/workspace/demo.txt"), new ToolContext(Map.of()));

		assertEquals("contents", response.output().result());
		assertEquals("read_file", session.names.get(0));
		assertEquals(Map.of("path", "/workspace/demo.txt"), session.arguments.get(0));
	}

	@Test
	void optionalNullArgumentsAreOmittedFromTheRequestMap() {
		RecordingSession session = new RecordingSession();
		SaaBasePythonRunner runner = new SaaBasePythonRunner();
		runner.setSession(session);

		runner.apply(new SaaBasePythonRunner.RunPythonToolRequest("print(1)"), new ToolContext(Map.of()));

		assertEquals("run_ipython_cell", session.names.get(0));
		assertEquals(Map.of("code", "print(1)"), session.arguments.get(0));
	}

	@Test
	@SuppressWarnings("unchecked")
	void editFileIncludesRuntimeDryRunDefault() {
		RecordingSession session = new RecordingSession();
		SaaFsFileEditor editor = new SaaFsFileEditor();
		editor.setSession(session);

		Map<String, Object>[] edits = new Map[] { Map.of("oldText", "a", "newText", "b") };
		editor.apply(new SaaFsFileEditor.EditFileToolRequest("/workspace/demo.txt", edits),
				new ToolContext(Map.of()));

		assertEquals("edit_file", session.names.get(0));
		assertEquals("/workspace/demo.txt", session.arguments.get(0).get("path"));
		assertEquals(Boolean.FALSE, session.arguments.get(0).get("dryRun"));
	}

	@Test
	void searchFilesSendsEmptyExcludePatternsWhenAbsent() {
		RecordingSession session = new RecordingSession();
		SaaFsFileSearcher searcher = new SaaFsFileSearcher();
		searcher.setSession(session);

		searcher.apply(new SaaFsFileSearcher.SearchFilesToolRequest("/workspace", "*.java", null),
				new ToolContext(Map.of()));

		assertEquals("search_files", session.names.get(0));
		assertEquals(0, ((String[]) session.arguments.get(0).get("excludePatterns")).length);
	}

	@Test
	void unboundSessionFailsFast() {
		SaaFsFileReader reader = new SaaFsFileReader();

		assertThrows(IllegalStateException.class, () -> reader.apply(
				new SaaFsFileReader.ReadFileToolRequest("/workspace/demo.txt"), new ToolContext(Map.of())));
	}

	@Test
	void sessionFailureBecomesToolErrorText() {
		RecordingSession session = new RecordingSession() {
			@Override
			public String callTool(String name, Map<String, Object> arguments) {
				throw new IllegalStateException("container gone");
			}
		};
		SaaFsFileReader reader = new SaaFsFileReader();
		reader.setSession(session);

		SaaFsFileReader.ReadFileToolResponse response = reader.apply(
				new SaaFsFileReader.ReadFileToolRequest("/workspace/demo.txt"), new ToolContext(Map.of()));

		assertTrue(response.output().result().contains("container gone"));
	}

	private static class RecordingSession implements SandboxSession {

		private final List<String> names = new ArrayList<>();

		private final List<Map<String, Object>> arguments = new ArrayList<>();

		@Override
		public SandboxType type() {
			return SandboxType.FILESYSTEM;
		}

		@Override
		public String callTool(String name, Map<String, Object> arguments) {
			this.names.add(name);
			this.arguments.add(arguments);
			return "contents";
		}

		@Override
		public Map<String, Object> addMcpServers(Map<String, Object> serverConfigs, boolean overwrite) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Map<String, Object> listTools(String toolType) {
			throw new UnsupportedOperationException();
		}

	}

}
