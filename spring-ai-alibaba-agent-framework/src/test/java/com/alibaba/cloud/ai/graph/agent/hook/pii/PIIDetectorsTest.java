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
package com.alibaba.cloud.ai.graph.agent.hook.pii;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PIIDetectorsTest {

	@Test
	void emailMatchEndsBeforeTheNextTableColumn() {
		String row = "|ada+team@example.ORG|Owner|";
		List<PIIMatch> matches = PIIDetectors.emailDetector().detect(row);

		assertEquals(1, matches.size());
		PIIMatch match = matches.get(0);
		assertEquals("ada+team@example.ORG", match.value);
		assertEquals(1, match.start);
		assertEquals("|Owner|", row.substring(match.end));
	}

	@Test
	void adjacentEmailColumnsProduceSeparateMatches() {
		List<PIIMatch> matches = PIIDetectors.emailDetector().detect("ada@example.org|bob@example.com");

		assertEquals(2, matches.size());
		assertEquals("ada@example.org", matches.get(0).value);
		assertEquals("bob@example.com", matches.get(1).value);
	}

}
