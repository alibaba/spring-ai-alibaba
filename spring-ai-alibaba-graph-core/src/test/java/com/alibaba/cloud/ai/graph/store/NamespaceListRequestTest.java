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
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

class NamespaceListRequestTest {

	@Test
	void buildingAnotherPageDoesNotModifyTheFirstRequest() {
		var builder = NamespaceListRequest.builder().namespace("users").maxDepth(2).limit(10);
		var first = builder.build();
		var second = builder.offset(10).namespace("projects").build();

		assertNotSame(first, second);
		assertEquals(List.of("users"), first.getNamespace());
		assertEquals(0, first.getOffset());
		assertEquals(List.of("projects"), second.getNamespace());
		assertEquals(10, second.getOffset());
		assertEquals(10, second.getLimit());
		assertEquals(2, second.getMaxDepth());
	}

	@Test
	void builtRequestDoesNotShareItsPrefixWithTheBuilderInput() {
		var prefix = new ArrayList<>(List.of("users"));
		var request = NamespaceListRequest.builder().namespace(prefix).build();

		prefix.set(0, "projects");

		assertEquals(List.of("users"), request.getNamespace());
	}

}
