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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.model.ToolContext;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


class GlobSearchToolTest {

	@TempDir
	Path tempDir;

	private GlobSearchTool globSearchTool;

	private ToolContext toolContext;

	@BeforeEach
	void setUp() {
		globSearchTool = new GlobSearchTool(tempDir.toString());
		toolContext = new ToolContext(Collections.emptyMap());
	}

	@Test
	void testValidGlobPattern() throws IOException {
		Files.createFile(tempDir.resolve("test.txt"));
		Files.createFile(tempDir.resolve("test.java"));

		GlobSearchTool.Request request = new GlobSearchTool.Request("*.txt", "/");
		String result = globSearchTool.apply(request, toolContext);

		assertNotNull(result);
		assertFalse(result.startsWith("Error:"));
		assertTrue(result.contains("test.txt"));
		assertFalse(result.contains("test.java"));
	}

	@Test
	void limitSelectsNewestMatchRegardlessOfWalkOrder() throws IOException {
		var tool = new GlobSearchTool(tempDir.toString(), 1);
		var request = new GlobSearchTool.Request("*.txt", "/");
		var files = List.of(Files.createFile(tempDir.resolve("a.txt")), Files.createFile(tempDir.resolve("b.txt")));

		for (Path newest : files) {
			for (Path file : files) {
				Files.setLastModifiedTime(file, FileTime.fromMillis(file.equals(newest) ? 20000 : 10000));
			}
			String result = tool.apply(request, toolContext);
			assertEquals("/" + newest.getFileName(), result.lines().findFirst().orElseThrow());
			assertTrue(result.contains("Truncated at 1"));
		}
	}

	@Test
	void exactLimitDoesNotReportTruncationForUnrelatedFiles() throws IOException {
		var tool = new GlobSearchTool(tempDir.toString(), 1);
		Files.createFile(tempDir.resolve("a.txt"));
		Files.createFile(tempDir.resolve("b.java"));

		assertEquals("/a.txt", tool.apply(new GlobSearchTool.Request("*.txt", "/"), toolContext));
		assertEquals("/b.java", tool.apply(new GlobSearchTool.Request("*.java", "/"), toolContext));
	}

	@Test
	void tiedMatchesUsePathOrderAtTheCutoff() throws IOException {
		var tool = new GlobSearchTool(tempDir.toString(), 2);
		for (String name : List.of("c.txt", "a.txt", "b.txt")) {
			Files.setLastModifiedTime(Files.createFile(tempDir.resolve(name)), FileTime.fromMillis(10000));
		}

		String result = tool.apply(new GlobSearchTool.Request("*.txt", "/"), toolContext);
		assertEquals(List.of("/a.txt", "/b.txt"), result.lines().limit(2).toList());
		assertFalse(result.contains("c.txt"));
	}

	@Test
	void testInvalidGlobPattern() {
		GlobSearchTool.Request request = new GlobSearchTool.Request("[", "/");
		String result = globSearchTool.apply(request, toolContext);
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("Invalid glob pattern syntax"));
	}

	@Test
	void testForbiddenBroadPatternMatchAll() {
		GlobSearchTool.Request request = new GlobSearchTool.Request("**/*", "/");
		String result = globSearchTool.apply(request, toolContext);
		assertTrue(result.startsWith("Error:"));
		assertTrue(result.contains("matches all files"));
		assertTrue(result.contains("not allowed"));
	}

	@Test
	void testPathTraversalAttack() {
		GlobSearchTool.Request request = new GlobSearchTool.Request("*.txt", "/../etc");
		String result = globSearchTool.apply(request, toolContext);
		assertTrue(result.startsWith("Error:"));
	}

	@Test
	void testNonExistentPath() {
		GlobSearchTool.Request request = new GlobSearchTool.Request("*.txt", "/nonexistent");
		String result = globSearchTool.apply(request, toolContext);
		assertEquals("No files found", result);
	}

	@Test
	void testEmptyDirectory() throws IOException {
		Path emptyDir = tempDir.resolve("empty");
		Files.createDirectory(emptyDir);

		GlobSearchTool.Request request = new GlobSearchTool.Request("*.txt", "/empty");
		String result = globSearchTool.apply(request, toolContext);

		assertEquals("No files found", result);
	}

	@Test
	void testAccessDeniedOnPosixSystems() throws IOException {
		if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			return;
		}

		Path restrictedDir = tempDir.resolve("restricted");
		Files.createDirectory(restrictedDir);

		Set<PosixFilePermission> noPerms = new HashSet<>();
		Files.setPosixFilePermissions(restrictedDir, noPerms);

		try {
			GlobSearchTool.Request request = new GlobSearchTool.Request("*.txt", "/restricted");
			String result = globSearchTool.apply(request, toolContext);

			assertTrue(result.equals("No files found") || result.startsWith("Error:"));
		}
		finally {
			Set<PosixFilePermission> restorePerms = new HashSet<>();
			restorePerms.add(PosixFilePermission.OWNER_READ);
			restorePerms.add(PosixFilePermission.OWNER_WRITE);
			restorePerms.add(PosixFilePermission.OWNER_EXECUTE);
			Files.setPosixFilePermissions(restrictedDir, restorePerms);
		}
	}

	@Test
	void testPatternMatchingAccuracy() throws IOException {
		Files.createFile(tempDir.resolve("test.txt"));
		Files.createFile(tempDir.resolve("test.java"));
		Files.createFile(tempDir.resolve("readme.md"));

		GlobSearchTool.Request request = new GlobSearchTool.Request("*.txt", "/");
		String result = globSearchTool.apply(request, toolContext);

		assertTrue(result.contains("test.txt"));
		assertFalse(result.contains("test.java"));
		assertFalse(result.contains("readme.md"));
	}

	@Test
	void testExceptionTypesExist() {
		assertNotNull(java.util.regex.PatternSyntaxException.class);
		assertNotNull(InvalidPathException.class);
		assertNotNull(IOException.class);

		try {
			throw new java.util.regex.PatternSyntaxException("test", "pattern", 0);
		}
		catch (java.util.regex.PatternSyntaxException e) {
			assertNotNull(e);
		}

		try {
			throw new InvalidPathException("test", "reason");
		}
		catch (InvalidPathException e) {
			assertNotNull(e);
		}
	}

}
