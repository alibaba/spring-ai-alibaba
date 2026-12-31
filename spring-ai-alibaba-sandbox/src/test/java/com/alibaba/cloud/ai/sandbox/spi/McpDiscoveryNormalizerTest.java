/*
 * Copyright 2024-2026 the original author or authors.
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

package com.alibaba.cloud.ai.sandbox.spi;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class McpDiscoveryNormalizerTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static final Map<String, Object> SCHEMA = Map.of("type", "object",
			"properties", Map.of("query", Map.of("type", "string")), "required", List.of("query"));

	@Test
	void normalizesDocumentedToolMetadataShapes() {
		Map<String, Object> function = Map.of("json_schema", Map.of("function",
				Map.of("description", "Search docs", "parameters", SCHEMA)));

		assertShape(function, "Search docs", SCHEMA);
		assertShape(Map.of("description", "Search docs", "inputSchema", SCHEMA), "Search docs", SCHEMA);
		assertShape(Map.of("description", "Search docs", "input_schema", SCHEMA), "Search docs", SCHEMA);
		assertShape(Map.of("description", "Search docs", "json_schema", SCHEMA), "Search docs", SCHEMA);
		assertShape(Map.of("json_schema", Map.of("parameters", SCHEMA)), "", SCHEMA);
		assertShape(Map.of("parameters", SCHEMA), "", SCHEMA);
		assertShape(SCHEMA, "", SCHEMA);
	}

	@Test
	void normalizesServerEnvelope() {
		Map<String, Object> metadata = Map.of("json_schema", Map.of("function",
				Map.of("description", "Search docs", "parameters", SCHEMA)));

		List<SandboxToolDiscovery> tools = McpDiscoveryNormalizer.normalize(
				Map.of("docs", Map.of("search", metadata)), "docs");

		assertEquals(1, tools.size());
		assertEquals("search", tools.get(0).name());
		assertEquals("Search docs", tools.get(0).description());
		assertJsonEquals(SCHEMA, tools.get(0).inputSchema());
	}

	@Test
	void normalizesEnvelopeToolsNamedLikeSchemaKeywords() {
		Map<String, Object> functionMetadata = Map.of("json_schema", Map.of("function",
				Map.of("description", "Tool", "parameters", SCHEMA)));
		Map<String, Object> nativeMetadata = Map.of("description", "Tool", "inputSchema", SCHEMA);
		Map<String, Map<String, Object>> cases = Map.of("properties", nativeMetadata, "inputSchema",
				functionMetadata, "input_schema", nativeMetadata, "parameters", nativeMetadata, "json_schema",
				nativeMetadata, "type", nativeMetadata);

		for (Map.Entry<String, Map<String, Object>> entry : cases.entrySet()) {
			String toolName = entry.getKey();
			List<SandboxToolDiscovery> tools = McpDiscoveryNormalizer.normalize(
					Map.of("docs", Map.of(toolName, entry.getValue())), "docs");

			assertEquals(1, tools.size(), toolName);
			assertEquals(toolName, tools.get(0).name(), toolName);
			assertEquals("Tool", tools.get(0).description(), toolName);
			assertJsonEquals(SCHEMA, tools.get(0).inputSchema());
		}
	}

	@Test
	void prefersFlatInterpretationWhenServerAndToolShareName() {
		Map<String, Object> metadata = Map.of("parameters", SCHEMA);
		List<SandboxToolDiscovery> tools = McpDiscoveryNormalizer.normalize(Map.of("fetch", metadata), "fetch");

		assertEquals(1, tools.size());
		assertEquals("fetch", tools.get(0).name());
		assertJsonEquals(SCHEMA, tools.get(0).inputSchema());
	}

	@Test
	void rejectsUnrecognizedDiscoveryResponse() {
		assertThrows(IllegalArgumentException.class,
				() -> McpDiscoveryNormalizer.normalize(Map.of("docs", Map.of("weird", "value")), "docs"));
	}

	private static void assertShape(Map<String, Object> metadata, String expectedDescription,
			Map<String, Object> expectedSchema) {
		List<SandboxToolDiscovery> tools = McpDiscoveryNormalizer.normalize(Map.of("search", metadata), "server");

		assertEquals(1, tools.size());
		assertEquals("search", tools.get(0).name());
		assertEquals(expectedDescription, tools.get(0).description());
		assertJsonEquals(expectedSchema, tools.get(0).inputSchema());
	}

	private static void assertJsonEquals(Map<String, Object> expected, Map<String, Object> actual) {
		assertEquals(MAPPER.valueToTree(expected), MAPPER.valueToTree(actual));
	}

}
