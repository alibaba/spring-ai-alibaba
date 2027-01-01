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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The {@code glob} tool description advertises a leading-slash pattern
 * ({@code /src/**\/*.xml}, "find all XML files under /src") as one of its examples. A path
 * produced by that form is only matched against the process working directory and
 * absolute paths, so the documented example cannot match anything unless the working
 * directory is the filesystem root itself.
 */
class GlobToolPatternMatchingTest {

	/**
	 * The documented example has to find files below the working directory, the same way
	 * the relative form does.
	 */
	@Test
	void documentedLeadingSlashPatternResolvesAgainstWorkingDirectory() throws Exception {
		Path base = Files.createTempDirectory(Path.of("target"), "glob-documented");
		Path xml = Files.writeString(Files.createDirectories(base.resolve("src").resolve("main"))
				.resolve("documented-form.xml"), "<root/>");

		String result = new GlobTool().apply("/src/main/*.xml", base);

		assertMatched(result, xml);
	}

	/**
	 * Regression guard: the trailing form documented for relative patterns keeps working.
	 */
	@Test
	void recursivePatternStillMatches() throws Exception {
		Path base = Files.createTempDirectory(Path.of("target"), "glob-recursive");
		Path xml = Files.writeString(Files.createDirectories(base.resolve("src").resolve("main"))
				.resolve("recursive-form.xml"), "<root/>");

		String result = new GlobTool().apply("**/recursive-form.xml", base);

		assertMatched(result, xml);
	}

	/**
	 * The documented {@code /src/**\/*.xml} finds files directly in {@code src} as well.
	 */
	@Test
	void recursiveSegmentMatchesNoDirectories() throws Exception {
		Path base = Files.createTempDirectory(Path.of("target"), "glob-zero");
		Path xml = Files.writeString(Files.createDirectories(base.resolve("src")).resolve("direct-form.xml"),
				"<root/>");

		assertMatched(new GlobTool().apply("/src/**/*.xml", base), xml);
		assertMatched(new GlobTool().apply("src/**/*.xml", base), xml);
	}

	/**
	 * A pattern that already matched as an absolute path keeps that meaning: it may not
	 * also pick up files that only its working-directory reading would reach.
	 */
	@Test
	void absolutePatternKeepsItsAbsoluteMeaning() throws Exception {
		Path base = Files.createTempDirectory(Path.of("target"), "glob-absolute").toAbsolutePath();
		// Windows absolute paths carry a drive letter, so a '/'-prefixed pattern never
		// matches one and both readings can never be in play at the same time.
		assumeTrue(base.getRoot().toString().replace('\\', '/').equals("/"),
				"the absolute and working-directory readings only overlap on a '/'-rooted platform");
		Path direct = Files.writeString(Files.createDirectories(base.resolve("src")).resolve("direct.xml"), "<root/>");

		// Its relative form repeats the working directory's own segments, so only the
		// working-directory reading of the pattern can reach it.
		Path mirroredDir = base;
		for (Path segment : base) {
			mirroredDir = mirroredDir.resolve(segment.toString());
		}
		Path mirrored = Files.writeString(Files.createDirectories(mirroredDir.resolve("src"))
				.resolve("broadened.xml"), "<root/>");

		String result = new GlobTool().apply(base.toString().replace('\\', '/') + "/src/*.xml", base);

		assertMatched(result, direct);
		assertFalse(result.contains(mirrored.getFileName().toString()),
				() -> "the absolute pattern also picked up its working-directory reading: " + result);
	}

	/**
	 * The no-match message quotes the pattern back, so containing the expected file name
	 * proves nothing; the returned path itself has to be compared.
	 */
	private static void assertMatched(String result, Path expected) {
		assertFalse(result.startsWith("No files found matching pattern"),
				() -> "the pattern matched nothing. Tool returned: " + result);
		Path normalized = expected.toAbsolutePath().normalize();
		assertTrue(result.lines().map(Paths::get).map(path -> path.toAbsolutePath().normalize())
				.anyMatch(normalized::equals),
				() -> "expected " + normalized + " in result: " + result);
	}

}
