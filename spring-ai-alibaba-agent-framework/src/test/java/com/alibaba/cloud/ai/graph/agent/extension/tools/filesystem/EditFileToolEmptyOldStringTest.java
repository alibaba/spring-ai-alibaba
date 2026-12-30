/*
 * Copyright 2025-2026 the original author or authors.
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

import com.alibaba.cloud.ai.graph.agent.extension.interceptor.FilesystemInterceptor;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.tool.ToolCallback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression for empty {@code old_string} hanging in {@link EditFileTool#countOccurrences}.
 */
class EditFileToolEmptyOldStringTest {

	private static ToolCallback editFileTool() {
		return FilesystemInterceptor.builder().build().getTools().stream()
				.filter(t -> "edit_file".equals(t.getToolDefinition().name()))
				.findFirst()
				.orElseThrow(() -> new AssertionError("edit_file tool not registered"));
	}

	private static String absoluteForwardSlash(Path path) {
		return path.toAbsolutePath().toString().replace('\\', '/');
	}

	private static String callOrError(ToolCallback callback, String json) {
		try {
			return callback.call(json);
		}
		catch (Exception ex) {
			return String.valueOf(ex.getMessage());
		}
	}

	@Test
	@Timeout(5)
	void emptyOldStringReturnsErrorWithoutHanging(@TempDir Path tempDir) throws Exception {
		Path file = Files.writeString(tempDir.resolve("app.yml"), "name: demo\n");

		String result = EditFileTool.editFileContent(file, "", "feature: true\n", false);

		assertEquals("Error: old_string cannot be empty", result);
		assertEquals("name: demo\n", Files.readString(file));
	}

	@Test
	@Timeout(5)
	void nullOldStringReturnsErrorWithoutHanging(@TempDir Path tempDir) throws Exception {
		Path file = Files.writeString(tempDir.resolve("app.yml"), "name: demo\n");

		String result = EditFileTool.editFileContent(file, null, "feature: true\n", false);

		assertEquals("Error: old_string cannot be empty", result);
		assertEquals("name: demo\n", Files.readString(file));
	}

	@Test
	@Timeout(5)
	void interceptorEditFileRejectsEmptyOldStringWithoutHanging(@TempDir Path tempDir) throws Exception {
		Path file = Files.writeString(tempDir.resolve("app.yml"), "name: demo\n");
		String json = "{\"file_path\": \"" + absoluteForwardSlash(file)
				+ "\", \"old_string\": \"\", \"new_string\": \"feature: true\\n\", \"replace_all\": false}";

		String result = callOrError(editFileTool(), json);

		assertTrue(result.contains("Error: old_string cannot be empty"), result);
		assertEquals("name: demo\n", Files.readString(file));
	}

	@Test
	@Timeout(5)
	void whitespaceOnlyOldStringStillReplaces(@TempDir Path tempDir) throws Exception {
		Path file = Files.writeString(tempDir.resolve("app.yml"), "hello world");

		String result = EditFileTool.editFileContent(file, " ", "-", false);

		assertTrue(result.startsWith("Successfully edited file:"), result);
		assertEquals("hello-world", Files.readString(file));
	}

	@Test
	@Timeout(5)
	void tabOnlyOldStringStillReplaces(@TempDir Path tempDir) throws Exception {
		Path file = Files.writeString(tempDir.resolve("app.yml"), "hello\tworld");

		String result = EditFileTool.editFileContent(file, "\t", "-", false);

		assertTrue(result.startsWith("Successfully edited file:"), result);
		assertEquals("hello-world", Files.readString(file));
	}
}
