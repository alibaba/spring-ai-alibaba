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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GrepSearchToolLineTest {

	@TempDir
	Path root;

	@Test
	void countsTrailingBlankLinesWithoutAddingOneAfterTheLastTerminator() throws IOException {
		Files.writeString(root.resolve("notes.txt"), "start\n\n\n");
		Files.writeString(root.resolve("single.txt"), "end\n");
		GrepSearchTool tool = new GrepSearchTool(root.toString(), false, 1);

		assertEquals("/notes.txt:2", tool.apply(new GrepSearchTool.Request("^$", "/", null, "count"), null));
	}

	@Test
	void reportsTheLineNumberOfABlankLineInACrlfFile() throws IOException {
		Files.writeString(root.resolve("notes.txt"), "start\r\n\r\n");
		GrepSearchTool tool = new GrepSearchTool(root.toString(), false, 1);

		assertEquals("/notes.txt:2:", tool.apply(new GrepSearchTool.Request("^$", "/", null, "content"), null));
	}

	@Test
	void emptyFileHasNoLinesToMatch() throws IOException {
		Files.createFile(root.resolve("empty.txt"));
		GrepSearchTool tool = new GrepSearchTool(root.toString(), false, 1);

		assertEquals("No matches found", tool.apply(new GrepSearchTool.Request("^$", "/", null, null), null));
	}

}
