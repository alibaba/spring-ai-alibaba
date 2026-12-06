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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code glob} tool description advertises a leading-slash pattern
 * ({@code /src/**\/*.xml}, "find all XML files under /src") as one of its examples. A path
 * produced by that form is only ever matched against the process working directory and
 * absolute paths, so the documented example cannot match anything unless the working
 * directory is the filesystem root itself.
 */
class GlobToolPatternMatchingTest {

	/**
	 * A pattern whose first segment is the working directory's own first segment must
	 * behave the same as the iterating form documented for relative patterns.
	 */
	@Test
	void documentedLeadingSlashPatternResolvesAgainstWorkingDirectory() throws Exception {
		Path fixture = Path.of("target", "saa-glob-fixture");
		Files.createDirectories(fixture);
		Path xml = Files.writeString(fixture.resolve("documented-form.xml"), "<root/>");

		String result = new GlobTool().apply("/target/saa-glob-fixture/*.xml", null);

		assertTrue(result.contains(xml.getFileName().toString()),
				() -> "the documented '/...' pattern matched nothing. Tool returned: " + result);
	}

	/**
	 * Regression guard: the trailing form documented for relative patterns keeps working.
	 */
	@Test
	void recursivePatternStillMatches() throws Exception {
		Path fixture = Path.of("target", "saa-glob-fixture");
		Files.createDirectories(fixture);
		Path xml = Files.writeString(fixture.resolve("recursive-form.xml"), "<root/>");

		String result = new GlobTool().apply("**/recursive-form.xml", null);

		assertTrue(result.contains(xml.getFileName().toString()),
				() -> "the documented '**' pattern stopped matching. Tool returned: " + result);
	}

}
