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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class GrepToolTest {

	@TempDir
	Path directory;

	@Test
	void reportsUnreadableFileInsteadOfClaimingNoMatches() throws IOException {
		Path unreadable = Files.writeString(directory.resolve("kunden.txt"), "Müller: Rabatt",
				StandardCharsets.ISO_8859_1);

		assertEquals("Search incomplete. Could not read: " + unreadable, search(null, "files_with_matches"));
	}

	@Test
	void retainsReadableMatchesAlongsideTheWarning() throws IOException {
		Path readable = Files.writeString(directory.resolve("offers.txt"), "Rabatt");
		Path unreadable = Files.writeString(directory.resolve("kunden.txt"), "Müller",
				StandardCharsets.ISO_8859_1);

		assertEquals(readable + ":1: Rabatt\nSearch incomplete. Could not read: " + unreadable,
				search("*.txt", "content"));
	}

	@Test
	void ignoresUnreadableFilesOutsideTheGlob() throws IOException {
		Files.writeString(directory.resolve("kunden.csv"), "Müller", StandardCharsets.ISO_8859_1);
		Path readable = Files.writeString(directory.resolve("offers.txt"), "Rabatt");

		assertEquals(readable + ": matched", search("*.txt", "count"));
		Files.writeString(readable, "no discount");
		assertEquals("No matches found for pattern: Rabatt", search("*.txt", "count"));
	}

	@Test
	@Timeout(5)
	void emptyPatternReturnsErrorWithoutDumpingTree() throws IOException {
		Files.writeString(directory.resolve("a.txt"), "hello");
		Files.writeString(directory.resolve("b.txt"), "world");

		String result = new GrepTool().apply(
				new GrepTool.GrepRequest("", directory.toString(), null, "content"), null);

		assertEquals("Error: pattern cannot be empty", result);
		assertFalse(result.contains("hello"));
		assertFalse(result.contains("world"));
	}

	@Test
	@Timeout(5)
	void nullPatternReturnsErrorWithoutDumpingTree() throws IOException {
		Files.writeString(directory.resolve("a.txt"), "hello");

		String result = new GrepTool().apply(
				new GrepTool.GrepRequest(null, directory.toString(), null, "content"), null);

		assertEquals("Error: pattern cannot be empty", result);
		assertFalse(result.contains("hello"));
	}

	@Test
	@Timeout(5)
	void whitespaceOnlyPatternStillMatches() throws IOException {
		Path file = Files.writeString(directory.resolve("spaced.txt"), "hello world");

		String result = new GrepTool().apply(
				new GrepTool.GrepRequest(" ", directory.toString(), null, "content"), null);

		assertEquals(file + ":1: hello world", result);
	}

	@Test
	@Timeout(5)
	void tabOnlyPatternStillMatches() throws IOException {
		Path file = Files.writeString(directory.resolve("tabbed.txt"), "hello\tworld");

		String result = new GrepTool().apply(
				new GrepTool.GrepRequest("\t", directory.toString(), null, "content"), null);

		assertEquals(file + ":1: hello\tworld", result);
	}

	private String search(String glob, String outputMode) {
		return new GrepTool().apply(new GrepTool.GrepRequest("Rabatt", directory.toString(), glob, outputMode), null);
	}

}
