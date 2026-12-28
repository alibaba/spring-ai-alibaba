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
package com.alibaba.cloud.ai.graph.agent.extension.tools.filesystem;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.alibaba.cloud.ai.graph.agent.extension.file.LocalFilesystemBackend;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReadFileToolTest {

	@TempDir
	Path directory;

	@Test
	void keepsSupplementaryCharactersIntactAcrossSuccessiveChunks() throws IOException {
		String first = "x".repeat(9_999);
		String second = "🧭" + "y".repeat(9_997);
		Path file = Files.writeString(directory.resolve("log.txt"), "header\n" + first + second + "𠮷\n\nnext\n");
		String expected = "     2\t" + first + "\n   2.1\t" + second + "\n   2.2\t𠮷\n     3\t\n     4\tnext";

		var request = new ReadFileTool.ReadFileRequest(file.toString(), 1, 3);
		assertEquals(expected, new ReadFileTool().apply(request, null));
		assertEquals(expected, new LocalFilesystemBackend(directory.toString()).read("log.txt", 1, 3));
	}

	@Test
	void keepsACompleteCharacterAtTheLimitInTheFirstChunk() throws IOException {
		String first = "x".repeat(9_998) + "🧭";
		Path file = Files.writeString(directory.resolve("log.txt"), first + "tail\nnext\n");
		String expected = "     1\t" + first + "\n   1.1\ttail";

		var request = new ReadFileTool.ReadFileRequest(file.toString(), 0, 1);
		assertEquals(expected, new ReadFileTool().apply(request, null));
		assertEquals(expected, new LocalFilesystemBackend(directory.toString()).read("log.txt", 0, 1));
	}

}
