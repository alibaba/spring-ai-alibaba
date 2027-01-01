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
package com.alibaba.cloud.ai.graph.agent.tools.internal;

import java.nio.file.Path;
import java.util.regex.PatternSyntaxException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GlobMatchersTest {

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {
			"**/a.txt       | a.txt         | true",
			"**/a.txt       | x/y/a.txt     | true",
			"**/a.txt       | ba.txt        | false",
			"src/**/a.txt   | src/a.txt     | true",
			"src/**/a.txt   | src/x/a.txt   | true",
			"src/**/a.txt   | srca.txt      | false",
			"**/src/**/*.js | src/a.js      | true",
			"**/**/a.txt    | a.txt         | true",
			"**/*.{js,ts}   | a.ts          | true",
			"{a,b}/**/*.js  | b/c.js        | true",
			"[{]/**/a.txt   | {/a.txt       | true",
			"src**/a.txt    | src/a.txt     | true",
			"src**/a.txt    | a.txt         | false",
			"{x/**/a,b}.txt | x/y/a.txt     | true",
			"{x/**/a,b}.txt | b.txt         | true",
			"*.txt          | x/a.txt       | false" })
	void matchesZeroOrMoreDirectories(String pattern, String path, boolean expected) {
		assertEquals(expected, GlobMatchers.compile(pattern).matches(Path.of(path)));
	}

	@Test
	void rejectsInvalidPatterns() {
		assertThrows(PatternSyntaxException.class, () -> GlobMatchers.compile("**/["));
		assertThrows(PatternSyntaxException.class, () -> GlobMatchers.compile("**/{a"));
	}

}
