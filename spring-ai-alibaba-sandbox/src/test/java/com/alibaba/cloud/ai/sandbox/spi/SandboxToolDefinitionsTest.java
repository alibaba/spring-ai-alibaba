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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.runtime.sandbox.tools.base.RunPythonTool;
import io.agentscope.runtime.sandbox.tools.base.RunShellCommandTool;
import io.agentscope.runtime.sandbox.tools.browser.ClickTool;
import io.agentscope.runtime.sandbox.tools.browser.CloseTool;
import io.agentscope.runtime.sandbox.tools.browser.ConsoleMessagesTool;
import io.agentscope.runtime.sandbox.tools.browser.DragTool;
import io.agentscope.runtime.sandbox.tools.browser.FileUploadTool;
import io.agentscope.runtime.sandbox.tools.browser.HandleDialogTool;
import io.agentscope.runtime.sandbox.tools.browser.HoverTool;
import io.agentscope.runtime.sandbox.tools.browser.NavigateBackTool;
import io.agentscope.runtime.sandbox.tools.browser.NavigateForwardTool;
import io.agentscope.runtime.sandbox.tools.browser.NavigateTool;
import io.agentscope.runtime.sandbox.tools.browser.NetworkRequestsTool;
import io.agentscope.runtime.sandbox.tools.browser.PdfSaveTool;
import io.agentscope.runtime.sandbox.tools.browser.PressKeyTool;
import io.agentscope.runtime.sandbox.tools.browser.ResizeTool;
import io.agentscope.runtime.sandbox.tools.browser.SelectOptionTool;
import io.agentscope.runtime.sandbox.tools.browser.SnapshotTool;
import io.agentscope.runtime.sandbox.tools.browser.TabCloseTool;
import io.agentscope.runtime.sandbox.tools.browser.TabListTool;
import io.agentscope.runtime.sandbox.tools.browser.TabNewTool;
import io.agentscope.runtime.sandbox.tools.browser.TabSelectTool;
import io.agentscope.runtime.sandbox.tools.browser.TakeScreenshotTool;
import io.agentscope.runtime.sandbox.tools.browser.TypeTool;
import io.agentscope.runtime.sandbox.tools.browser.WaitForTool;
import io.agentscope.runtime.sandbox.tools.fs.CreateDirectoryTool;
import io.agentscope.runtime.sandbox.tools.fs.DirectoryTreeTool;
import io.agentscope.runtime.sandbox.tools.fs.EditFileTool;
import io.agentscope.runtime.sandbox.tools.fs.GetFileInfoTool;
import io.agentscope.runtime.sandbox.tools.fs.ListAllowedDirectoriesTool;
import io.agentscope.runtime.sandbox.tools.fs.ListDirectoryTool;
import io.agentscope.runtime.sandbox.tools.fs.MoveFileTool;
import io.agentscope.runtime.sandbox.tools.fs.ReadFileTool;
import io.agentscope.runtime.sandbox.tools.fs.ReadMultipleFilesTool;
import io.agentscope.runtime.sandbox.tools.fs.SearchFilesTool;
import io.agentscope.runtime.sandbox.tools.fs.WriteFileTool;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The SPI keeps model-visible tool metadata inside this module. These tests lock the
 * definitions to what the bundled AgentScope Runtime 1.0.2 sandbox tools expose, so a
 * drift in either side fails the build.
 */
class SandboxToolDefinitionsTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Test
	void definitionsCoverAllBuiltInTools() {
		assertEquals(36, SandboxToolDefinitions.ALL.size());
		List<String> names = SandboxToolDefinitions.ALL.stream().map(SandboxToolSchema::name).toList();
		assertEquals(names.size(), names.stream().distinct().count());
		for (SandboxToolSchema definition : SandboxToolDefinitions.ALL) {
			assertTrue(definition.inputSchema().contains("\"type\":\"object\""),
					definition.name() + " schema should be an object schema");
			assertTrue(definition.wireName() != null && !definition.wireName().isBlank(),
					definition.name() + " must declare a wire name");
		}
	}

	@Test
	void metadataMatchesBundledRuntimeTools() throws Exception {
		Map<String, SandboxToolSchema> byName = new LinkedHashMap<>();
		for (SandboxToolSchema definition : SandboxToolDefinitions.ALL) {
			byName.put(definition.name(), definition);
		}
		assertRuntimeTool(new RunPythonTool(), byName);
		assertRuntimeTool(new RunShellCommandTool(), byName);
		assertRuntimeTool(new NavigateTool(), byName);
		assertRuntimeTool(new ClickTool(), byName);
		assertRuntimeTool(new TypeTool(), byName);
		assertRuntimeTool(new SnapshotTool(), byName);
		assertRuntimeTool(new TakeScreenshotTool(), byName);
		assertRuntimeTool(new CloseTool(), byName);
		assertRuntimeTool(new HoverTool(), byName);
		assertRuntimeTool(new DragTool(), byName);
		assertRuntimeTool(new ConsoleMessagesTool(), byName);
		assertRuntimeTool(new FileUploadTool(), byName);
		assertRuntimeTool(new HandleDialogTool(), byName);
		assertRuntimeTool(new NavigateBackTool(), byName);
		assertRuntimeTool(new NavigateForwardTool(), byName);
		assertRuntimeTool(new NetworkRequestsTool(), byName);
		assertRuntimeTool(new PdfSaveTool(), byName);
		assertRuntimeTool(new PressKeyTool(), byName);
		assertRuntimeTool(new ResizeTool(), byName);
		assertRuntimeTool(new SelectOptionTool(), byName);
		assertRuntimeTool(new TabCloseTool(), byName);
		assertRuntimeTool(new TabListTool(), byName);
		assertRuntimeTool(new TabNewTool(), byName);
		assertRuntimeTool(new TabSelectTool(), byName);
		assertRuntimeTool(new WaitForTool(), byName);
		assertRuntimeTool(new CreateDirectoryTool(), byName);
		assertRuntimeTool(new DirectoryTreeTool(), byName);
		assertRuntimeTool(new EditFileTool(), byName);
		assertRuntimeTool(new GetFileInfoTool(), byName);
		assertRuntimeTool(new ListAllowedDirectoriesTool(), byName);
		assertRuntimeTool(new ListDirectoryTool(), byName);
		assertRuntimeTool(new MoveFileTool(), byName);
		assertRuntimeTool(new ReadFileTool(), byName);
		assertRuntimeTool(new ReadMultipleFilesTool(), byName);
		assertRuntimeTool(new SearchFilesTool(), byName);
		assertRuntimeTool(new WriteFileTool(), byName);
	}

	private static void assertRuntimeTool(io.agentscope.runtime.sandbox.tools.SandboxTool runtimeTool,
			Map<String, SandboxToolSchema> byName) throws Exception {
		SandboxToolSchema definition = byName.get(runtimeTool.getName());
		assertTrue(definition != null, "missing definition for " + runtimeTool.getName());
		assertEquals(runtimeTool.getDescription(), definition.description());
		@SuppressWarnings("unchecked")
		Map<String, Object> expected = MAPPER.readValue(MAPPER.writeValueAsString(runtimeTool.getSchema()), Map.class);
		@SuppressWarnings("unchecked")
		Map<String, Object> actual = MAPPER.readValue(definition.inputSchema(), Map.class);
		assertEquals(expected, actual, "schema mismatch for " + runtimeTool.getName());
	}

}
