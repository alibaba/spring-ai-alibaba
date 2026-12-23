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
package com.alibaba.cloud.ai.studio.admin.builder.generator.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CodeGenUtilsTest {

	@Test
	void multiLineInstructionRoundTripsThroughAJavaStringLiteral(@TempDir Path directory) throws Exception {
		StringBuilder controls = new StringBuilder();
		for (char control = 0; control < 32; control++) {
			controls.append(control);
		}
		String instruction = "首行\r\n\"quoted\"\tC:\\work\\file\nnext\r\\n\\u000a\b\f" + controls;
		String source = "public class Prompt { public static final String TEXT = \""
				+ CodeGenUtils.esc(instruction) + "\"; }";
		Path file = Files.writeString(directory.resolve("Prompt.java"), source);
		assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-encoding", "UTF-8",
				"-proc:none", file.toString()));
		try (var loader = new URLClassLoader(new URL[] { directory.toUri().toURL() }, null)) {
			assertEquals(instruction, loader.loadClass("Prompt").getField("TEXT").get(null));
		}
	}

	@Test
	void nullAndEmptyValuesStayEmpty() {
		assertEquals("", CodeGenUtils.esc(null));
		assertEquals("", CodeGenUtils.esc(""));
	}

}
