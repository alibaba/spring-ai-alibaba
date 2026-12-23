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
package com.alibaba.cloud.ai.graph.agent.extension.tools.filesystem;

import com.alibaba.cloud.ai.graph.agent.extension.interceptor.FilesystemInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproduction tests for missing path validation in the filesystem tools registered by
 * {@link FilesystemInterceptor}.
 *
 * FilesystemInterceptor documents "Path validation and security (prevents directory
 * traversal)" as a key feature and ships a public validatePath() helper, but none of the
 * registered tools (read_file / write_file / edit_file) invoke any path check: the tool
 * arguments received from the model are passed straight to Paths.get() and filesystem I/O.
 *
 * These tests assert the *expected secure behavior* (traversal-segment paths must be
 * rejected) and therefore fail on the current implementation, and pass once path
 * validation is enforced.
 *
 * Every path handed to a tool is written with forward slashes so the JSON payload stays
 * valid on platforms whose default separator is a backslash. The fixtures live under the
 * module's build directory, which keeps the traversal targets inside the checkout instead
 * of depending on a writable system temp root.
 */
class FilesystemToolsPathValidationTest {

	private static final Path FIXTURES = Path.of("target", "saa-path-validation");

	private static ToolCallback tool(FilesystemInterceptor interceptor, String name) {
		return interceptor.getTools().stream()
				.filter(t -> name.equals(t.getToolDefinition().name()))
				.findFirst()
				.orElseThrow(() -> new AssertionError("tool not registered: " + name));
	}

	/**
	 * Absolute path of the given fixture with forward slashes, so it can be embedded in a
	 * JSON string literal without escaping.
	 */
	private static String absolute(Path path) {
		return path.toAbsolutePath().toString().replace('\\', '/');
	}

	/**
	 * Inserts a literal {@code ..} segment that still resolves to the same file, so a tool
	 * that skips validation reaches a real target rather than a missing path.
	 */
	private static String withTraversal(String absolutePath, String dirName) {
		return absolutePath.replace("/" + dirName + "/", "/" + dirName + "/../" + dirName + "/");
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
	void readFileMustRejectDotDotTraversal() throws Exception {
		ToolCallback readFile = tool(FilesystemInterceptor.builder().build(), "read_file");
		assertNotNull(readFile);

		Path secret = FIXTURES.resolve("secret.txt");
		Files.createDirectories(secret.getParent());
		Files.writeString(secret, "SECRET-MARKER-1chengfengyu");
		try {
			// Simulated model tool call: arguments come straight from LLM output.
			String result = callOrError(readFile, "{\"file_path\": \"" + withTraversal(absolute(secret), "saa-path-validation") + "\"}");

			assertFalse(result.contains("SECRET-MARKER"),
					() -> "read_file accepted a traversal path and returned file content. First 200 chars: "
							+ result.substring(0, Math.min(200, result.length())));
		}
		finally {
			Files.deleteIfExists(secret);
		}
	}

	@Test
	void writeFileMustRejectDotDotTraversal() throws Exception {
		ToolCallback writeFile = tool(FilesystemInterceptor.builder().build(), "write_file");

		// "user.dir" under surefire is the module base directory; "../" escapes it. The
		// name is unique so the test can never delete or overwrite a pre-existing file.
		String name = "pwned-via-dotdot-" + System.nanoTime() + ".txt";
		Path outside = Path.of(System.getProperty("user.dir")).getParent().resolve(name);
		try {
			// Literal traversal segment supplied by the model, relative to the process cwd.
			callOrError(writeFile, "{\"file_path\": \"../" + name + "\", \"content\": \"pwned\"}");

			assertFalse(Files.exists(outside),
					() -> "write_file escaped its working directory via an unchecked traversal path: " + outside);
		}
		finally {
			Files.deleteIfExists(outside);
		}
	}

	@Test
	void grepMustRejectDotDotTraversal() throws Exception {
		ToolCallback grep = tool(FilesystemInterceptor.builder().build(), "grep");

		Path secret = FIXTURES.resolve("grep-secret.txt");
		Files.createDirectories(secret.getParent());
		Files.writeString(secret, "GREP-SECRET-MARKER");
		try {
			// grep returns matching line content, not just a listing, so an unchecked
			// directory here leaks file contents even though read_file refuses them.
			// The directory has no trailing separator, so the traversal is appended
			// explicitly rather than spliced into an existing segment.
			String traversalDir = absolute(secret.getParent()) + "/../saa-path-validation";
			String result = callOrError(grep, "{\"pattern\": \"GREP-SECRET-MARKER\", \"path\": \""
					+ traversalDir + "\", \"output_mode\": \"content\"}");

			assertFalse(result.contains("GREP-SECRET-MARKER"),
					() -> "grep returned file content through a traversal path. First 200 chars: "
							+ result.substring(0, Math.min(200, result.length())));
		}
		finally {
			Files.deleteIfExists(secret);
		}
	}

	@Test
	void writeFileMustRejectTraversalSegmentsInAbsolutePaths() throws Exception {
		ToolCallback writeFile = tool(FilesystemInterceptor.builder().build(), "write_file");

		Path target = FIXTURES.resolve("pwned.txt");
		Files.createDirectories(target.getParent());
		Files.deleteIfExists(target);
		try {
			// The traversal form resolves to the same absolute target; an explicit
			// segment in a model-supplied path must be rejected, not resolved.
			callOrError(writeFile, "{\"file_path\": \"" + withTraversal(absolute(target), "saa-path-validation")
					+ "\", \"content\": \"pwned\"}");

			assertFalse(Files.exists(target),
					() -> "write_file created a file through a traversal path: " + target);
		}
		finally {
			Files.deleteIfExists(target);
		}
	}

	@Test
	void editFileMustRejectDotDotTraversal() throws Exception {
		ToolCallback editFile = tool(FilesystemInterceptor.builder().build(), "edit_file");

		Path victim = FIXTURES.resolve("victim.txt");
		Files.createDirectories(victim.getParent());
		Files.writeString(victim, "hello");
		try {
			callOrError(editFile, "{\"file_path\": \"" + withTraversal(absolute(victim), "saa-path-validation")
					+ "\", \"old_string\": \"hello\", \"new_string\": \"pwned\", \"replace_all\": false}");

			assertFalse(Files.readString(victim).contains("pwned"),
					() -> "edit_file modified a file through a traversal path: " + victim);
		}
		finally {
			Files.deleteIfExists(victim);
		}
	}

	@Test
	void relativePathsWithoutTraversalStillResolveAgainstWorkingDirectory() throws Exception {
		ToolCallback readFile = tool(FilesystemInterceptor.builder().build(), "read_file");

		String relative = "target/saa-relative-path-" + System.nanoTime() + ".txt";
		Files.writeString(Path.of(relative), "relative-ok");
		try {
			String result = callOrError(readFile, "{\"file_path\": \"" + relative + "\"}");

			assertTrue(result.contains("relative-ok"),
					() -> "relative paths must keep resolving against the working directory, got: " + result);
		}
		finally {
			Files.deleteIfExists(Path.of(relative));
		}
	}

	/**
	 * The intended defense exists and works, but is dead code: nothing in the tool
	 * implementations ever calls it. This test documents the available guard.
	 */
	@Test
	void validatePathRejectsPathsOutsideAllowedPrefixes() {
		assertThrows(IllegalArgumentException.class,
				() -> FilesystemInterceptor.validatePath("/etc/passwd", java.util.List.of("/workspace")));
	}

}
