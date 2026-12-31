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
package com.alibaba.cloud.ai.graph.store;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoreSearchRequestTest {

	@Test
	void buildingAnotherPageDoesNotModifyTheFirstRequest() {
		var builder = StoreSearchRequest.builder()
			.namespace("users")
			.query("alice")
			.filter(Map.of("role", "admin"))
			.sortFields(List.of("createdAt"))
			.limit(10);
		var first = builder.build();
		var second = builder.offset(10).namespace("projects").query("bob").build();

		assertNotSame(first, second);
		assertEquals(List.of("users"), first.getNamespace());
		assertEquals("alice", first.getQuery());
		assertEquals(0, first.getOffset());
		assertEquals(List.of("projects"), second.getNamespace());
		assertEquals("bob", second.getQuery());
		assertEquals(10, second.getOffset());
		assertEquals(10, second.getLimit());
		assertEquals(Map.of("role", "admin"), second.getFilter());
		assertEquals(List.of("createdAt"), second.getSortFields());
	}

	@Test
	void builtRequestDoesNotShareCollectionsWithTheBuilderInput() {
		var namespace = new ArrayList<>(List.of("users"));
		var filter = new HashMap<String, Object>(Map.of("role", "admin"));
		var sortFields = new ArrayList<>(List.of("createdAt"));
		var request = StoreSearchRequest.builder()
			.namespace(namespace)
			.filter(filter)
			.sortFields(sortFields)
			.exactNamespace(true)
			.ascending(false)
			.build();

		namespace.set(0, "projects");
		filter.put("role", "guest");
		sortFields.set(0, "updatedAt");

		assertEquals(List.of("users"), request.getNamespace());
		assertEquals(Map.of("role", "admin"), request.getFilter());
		assertEquals(List.of("createdAt"), request.getSortFields());
		assertTrue(request.isExactNamespace());
		assertFalse(request.isAscending());
	}

}
