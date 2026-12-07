/*
 * Copyright 2025-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.agent.hooks.pii;

import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIDetectors;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIMatch;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The URL detector must cover the whole URL, so that redaction does not leave the path
 * and query (tokens, keys, user names) in the text.
 */
class PIIUrlDetectorTest {

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {
			"See https://example.com/reset?token=abc123&user=alice now | https://example.com/reset?token=abc123&user=alice",
			"Key: https://api.example.com?key=SECRET. | https://api.example.com?key=SECRET",
			"Call https://api.example.com:8443/v1/items#top today | https://api.example.com:8443/v1/items#top",
			"(docs at https://example.com/docs) | https://example.com/docs",
			"Home page: http://example.com | http://example.com",
			"Home page: https://example.com/, thanks | https://example.com/" })
	void detectsTheWholeUrl(String text, String expectedUrl) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect(text);

		assertEquals(1, matches.size(), () -> "matches: " + matches);
		assertEquals(expectedUrl, matches.get(0).value);
		assertEquals(text.indexOf(expectedUrl), matches.get(0).start);
	}

}
