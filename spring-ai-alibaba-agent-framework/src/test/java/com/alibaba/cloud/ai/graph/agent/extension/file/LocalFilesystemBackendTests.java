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
package com.alibaba.cloud.ai.graph.agent.extension.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LocalFilesystemBackendTests {

	@Test
	void virtualModeRejectsSymlinkedDirectoryEscapingRoot(@TempDir Path tempDir) throws IOException {
		Path root = Files.createDirectory(tempDir.resolve("root"));
		Path outside = Files.createDirectory(tempDir.resolve("outside"));
		Path secret = Files.writeString(outside.resolve("secret.txt"), "outside-secret");
		Path escapedDirectory = root.resolve("escape");
		assumeTrue(createDirectoryLink(escapedDirectory, outside), "Directory links are not supported");
		try {
			LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), true, 10);

			String content = backend.read("/escape/secret.txt", 0, 10);
			assertTrue(content.startsWith("Error:"), content);
			assertFalse(content.contains("outside-secret"));
			assertTrue(backend.lsInfo("/escape").isEmpty());

			WriteResult writeResult = backend.write("/escape/created.txt", "pwned");
			assertNotNull(writeResult.getError());
			assertFalse(Files.exists(outside.resolve("created.txt")));

			EditResult editResult = backend.edit("/escape/secret.txt", "outside", "changed", false);
			assertNotNull(editResult.getError());
			assertEquals("outside-secret", Files.readString(secret));
		}
		finally {
			deleteLink(escapedDirectory);
		}
	}

	@Test
	void virtualModeRejectsWritesThroughDanglingSymlink(@TempDir Path tempDir) throws IOException {
		Path root = Files.createDirectory(tempDir.resolve("root"));
		Path outside = Files.createDirectory(tempDir.resolve("outside"));
		Path missing = outside.resolve("missing");
		Path dangling = root.resolve("dangling");
		Files.createDirectory(missing);
		assumeTrue(createDirectoryLink(dangling, missing), "Directory links are not supported");
		Files.delete(missing);
		try {
			LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), true, 10);
			WriteResult result = backend.write("/dangling/created.txt", "pwned");

			assertNotNull(result.getError());
			assertFalse(Files.exists(missing));
		}
		finally {
			deleteLink(dangling);
		}
	}

	@Test
	void virtualModeKeepsSymlinksResolvingInsideRootUsable(@TempDir Path tempDir) throws IOException {
		Path root = Files.createDirectory(tempDir.resolve("root"));
		Path realDirectory = Files.createDirectory(root.resolve("real"));
		Files.writeString(realDirectory.resolve("inside.txt"), "inside-content");
		Path alias = root.resolve("alias");
		assumeTrue(createDirectoryLink(alias, realDirectory), "Directory links are not supported");
		try {
			LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), true, 10);

			assertTrue(backend.read("/alias/inside.txt", 0, 10).contains("inside-content"));
		}
		finally {
			deleteLink(alias);
		}
	}

	@Test
	void readAndEditRejectFilesLargerThanMaxFileSize(@TempDir Path root) throws IOException {
		Files.writeString(root.resolve("small.txt"), "small-content");
		Files.writeString(root.resolve("boundary.txt"), "a".repeat(1024 * 1024));
		Files.write(root.resolve("large.txt"), new byte[1024 * 1024 + 1]);
		LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), false, 1);

		assertTrue(backend.read("small.txt", 0, 10).contains("small-content"));
		assertFalse(backend.read("boundary.txt", 0, 1).startsWith("Error:"));
		String readResult = backend.read("large.txt", 0, 10);
		assertTrue(readResult.startsWith("Error:"), readResult);
		assertTrue(readResult.contains("exceeds maximum size"), readResult);

		EditResult editResult = backend.edit("large.txt", "x", "y", false);
		assertNotNull(editResult.getError());
		assertTrue(editResult.getError().contains("exceeds maximum size"), editResult.getError());
	}

	@Test
	@Timeout(5)
	void editRejectsEmptyOldStringWithoutHanging(@TempDir Path root) throws IOException {
		Files.writeString(root.resolve("app.yml"), "name: demo\n");
		LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), false, 10);

		EditResult emptyResult = backend.edit("app.yml", "", "feature: true\n", false);
		assertEquals("Error: old_string cannot be empty", emptyResult.getError());
		assertEquals(0, emptyResult.getOccurrences());
		assertEquals("name: demo\n", Files.readString(root.resolve("app.yml")));

		EditResult nullResult = backend.edit("app.yml", null, "feature: true\n", false);
		assertEquals("Error: old_string cannot be empty", nullResult.getError());
		assertEquals("name: demo\n", Files.readString(root.resolve("app.yml")));
	}

	@Test
	@Timeout(5)
	void editAllowsWhitespaceOnlyOldString(@TempDir Path root) throws IOException {
		Files.writeString(root.resolve("app.yml"), "hello world");
		LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), false, 10);

		EditResult result = backend.edit("app.yml", " ", "-", false);
		assertNull(result.getError());
		assertEquals(1, result.getOccurrences());
		assertEquals("hello-world", Files.readString(root.resolve("app.yml")));
	}

	@Test
	@Timeout(5)
	void editAllowsTabOnlyOldString(@TempDir Path root) throws IOException {
		Files.writeString(root.resolve("app.yml"), "hello\tworld");
		LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), false, 10);

		EditResult result = backend.edit("app.yml", "\t", "-", false);
		assertNull(result.getError());
		assertEquals(1, result.getOccurrences());
		assertEquals("hello-world", Files.readString(root.resolve("app.yml")));
	}

	@Test
	@Timeout(5)
	void grepRawRejectsEmptyPatternWithoutDumpingTree(@TempDir Path root) throws IOException {
		Files.writeString(root.resolve("a.txt"), "hello");
		Files.writeString(root.resolve("b.txt"), "world");
		LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), false, 10);

		Object emptyResult = backend.grepRaw("", ".", null);
		assertEquals("Error: pattern cannot be empty", emptyResult);

		Object nullResult = backend.grepRaw(null, ".", null);
		assertEquals("Error: pattern cannot be empty", nullResult);
	}

	@Test
	@Timeout(5)
	void grepRawAllowsWhitespaceOnlyPattern(@TempDir Path root) throws IOException {
		Files.writeString(root.resolve("spaced.txt"), "hello world");
		LocalFilesystemBackend backend = new LocalFilesystemBackend(root.toString(), false, 10);

		Object result = backend.grepRaw(" ", ".", null);
		assertTrue(result instanceof List<?>, String.valueOf(result));
		@SuppressWarnings("unchecked")
		List<GrepMatch> matches = (List<GrepMatch>) result;
		assertFalse(matches.isEmpty());
		assertTrue(matches.stream().anyMatch(match -> match.getText().contains("hello world")));
	}

	@Test
	@Timeout(15)
	void ripgrepReadsMatchesWhileDrainingLargeStderr(@TempDir Path tempDir) throws Exception {
		Path target = Files.writeString(tempDir.resolve("target.txt"), "needle");
		String jsonPath = target.toAbsolutePath().toString().replace('\\', '/');
		String matchLine = "{\"type\":\"match\",\"data\":{\"path\":{\"text\":\"" + jsonPath
				+ "\"},\"line_number\":2,\"lines\":{\"text\":\"needle\\n\"}}}";
		Path outputFile = Files.writeString(tempDir.resolve("match.json"), matchLine);
		String source = """
				import java.nio.file.Files;
				import java.nio.file.Path;

				public class RipgrepTestProcess {
					public static void main(String[] args) throws Exception {
						System.err.print("x".repeat(200_000));
						System.err.flush();
						System.out.println(Files.readString(Path.of(args[0])));
						System.out.flush();
					}
				}
				""";
		Path helper = writeProcessSource(tempDir, source);
		LocalFilesystemBackend backend = new LocalFilesystemBackend(tempDir.toString(), false, 10);

		Map<String, List<LocalFilesystemBackend.LineMatch>> results = backend.executeRipgrepCommand(
				List.of(javaExecutable(), helper.toString(), outputFile.toString()), Duration.ofSeconds(10));

		assertNotNull(results);
		List<LocalFilesystemBackend.LineMatch> matches = results.get(Paths.get(jsonPath).toString());
		assertNotNull(matches, "results=" + results + ", expectedKey=" + Paths.get(jsonPath));
		assertEquals(1, matches.size());
		assertEquals(2, matches.get(0).lineNum);
		assertEquals("needle", matches.get(0).lineText);
	}

	@Test
	@Timeout(10)
	void ripgrepTimeoutTerminatesHungProcess(@TempDir Path tempDir) throws Exception {
		String source = """
				public class RipgrepTestProcess {
					public static void main(String[] args) throws Exception {
						Thread.sleep(30_000L);
					}
				}
				""";
		Path helper = writeProcessSource(tempDir, source);
		LocalFilesystemBackend backend = new LocalFilesystemBackend(tempDir.toString(), false, 10);

		long startNanos = System.nanoTime();
		Map<String, List<LocalFilesystemBackend.LineMatch>> results = backend.executeRipgrepCommand(
				List.of(javaExecutable(), helper.toString()), Duration.ofMillis(500));
		long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

		assertNull(results);
		assertTrue(elapsedMillis < 5_000L, "Timed out ripgrep command took " + elapsedMillis + " ms");
	}

	private static Path writeProcessSource(Path directory, String source) throws IOException {
		Path sourceFile = directory.resolve("RipgrepTestProcess.java");
		Files.writeString(sourceFile, source);
		return sourceFile;
	}

	private static String javaExecutable() {
		String executable = isWindows() ? "java.exe" : "java";
		return Path.of(System.getProperty("java.home"), "bin", executable).toString();
	}

	private static boolean isWindows() {
		return System.getProperty("os.name", "").toLowerCase().contains("win");
	}

	private static boolean createDirectoryLink(Path link, Path target) {
		try {
			Files.createSymbolicLink(link, target);
			return true;
		}
		catch (UnsupportedOperationException | IOException | SecurityException e) {
			if (!isWindows() || !Files.isDirectory(target)) {
				return false;
			}
			try {
				Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
					.redirectErrorStream(true)
					.start();
				process.getInputStream().readAllBytes();
				return process.waitFor() == 0 && Files.exists(link, LinkOption.NOFOLLOW_LINKS);
			}
			catch (IOException | InterruptedException ex) {
				if (ex instanceof InterruptedException) {
					Thread.currentThread().interrupt();
				}
				return false;
			}
		}
	}

	private static void deleteLink(Path link) {
		try {
			Files.deleteIfExists(link);
		}
		catch (IOException ignored) {
			if (!isWindows()) {
				return;
			}
			try {
				Process process = new ProcessBuilder("cmd", "/c", "rmdir", link.toString())
					.redirectErrorStream(true)
					.start();
				process.getInputStream().readAllBytes();
				process.waitFor();
			}
			catch (IOException | InterruptedException ex) {
				if (ex instanceof InterruptedException) {
					Thread.currentThread().interrupt();
				}
			}
		}
	}

}
