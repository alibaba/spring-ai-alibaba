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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ListFilesToolTest {

	@TempDir
	Path directory;

	@Test
	void rejectsParentDirectorySegments() {
		Path rejectedPath = directory.resolve("missing").resolve("..");

		String result = new ListFilesTool().apply(rejectedPath.toString(), null);

		assertTrue(result.contains("Path traversal not allowed"), result);
	}

	@Test
	void listsFilesInAValidDirectory() throws IOException {
		Path file = Files.createFile(directory.resolve("example.txt"));

		String result = new ListFilesTool().apply(directory.toString(), null);

		assertEquals(file.toString(), result);
	}

}
