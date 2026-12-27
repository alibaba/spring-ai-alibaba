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
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ObjectToCodeUtilTest {

	@Test
	void largeRouteMapsCompileAndPreserveTheirEntries(@TempDir Path directory) throws Exception {
		Map<String, String> routes = new LinkedHashMap<>();
		for (int i = 1; i <= 11; i++) {
			routes.put("case_" + i, "node_" + i);
		}

		String source = "import java.util.Map; public class Routes { public static final Map<String, String> TARGETS = "
				+ ObjectToCodeUtil.toCode(routes) + "; }";
		Path file = Files.writeString(directory.resolve("Routes.java"), source);
		assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-encoding", "UTF-8", "-proc:none",
				file.toString()));
		try (var loader = new URLClassLoader(new URL[] { directory.toUri().toURL() }, null)) {
			assertEquals(routes, loader.loadClass("Routes").getField("TARGETS").get(null));
		}
	}

	@Test
	void smallMapsKeepTheirExistingLiteral() {
		assertEquals("Map.of()", ObjectToCodeUtil.toCode(Map.of()));
		assertEquals("Map.of(\"case_1\", \"node_1\")", ObjectToCodeUtil.toCode(Map.of("case_1", "node_1")));
	}

}
