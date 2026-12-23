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

package com.alibaba.cloud.ai.agent.studio.controller;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import com.alibaba.cloud.ai.agent.studio.dto.GraphRunResponse;
import com.alibaba.cloud.ai.agent.studio.dto.messages.MessageDTO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StudioJsonSupportTest {

	@Test
	void errorJsonIsValidForMessagesWithSpecialCharacters() throws Exception {
		String rawMessage = "Failed at C:\\temp\\x\r\n\t\"quoted\" and \\\"escaped\\\" \u0001end";
		IllegalStateException error = new IllegalStateException(rawMessage);

		String json = StudioJsonSupport.errorJson(StudioJsonSupport.newMapper(), error);

		JsonNode parsed = new ObjectMapper().readTree(json);
		assertThat(parsed.get("error").asBoolean()).isTrue();
		assertThat(parsed.get("errorType").asText()).isEqualTo("IllegalStateException");
		assertThat(parsed.get("errorMessage").asText()).isEqualTo(rawMessage);
	}

	@Test
	void errorJsonUsesDefaultMessageWhenNull() throws Exception {
		RuntimeException error = new RuntimeException((String) null);

		String json = StudioJsonSupport.errorJson(StudioJsonSupport.newMapper(), error);

		JsonNode parsed = new ObjectMapper().readTree(json);
		assertThat(parsed.get("error").asBoolean()).isTrue();
		assertThat(parsed.get("errorType").asText()).isEqualTo("RuntimeException");
		assertThat(parsed.get("errorMessage").asText()).isEqualTo("Unknown error occurred");
	}

	@Test
	void mapperSerializesJavaTimeInState() throws Exception {
		Map<String, Object> stateData = new LinkedHashMap<>();
		stateData.put("instant", Instant.parse("2026-12-07T00:00:00Z"));
		stateData.put("localDateTime", LocalDateTime.of(2026, 12, 7, 12, 30, 0));
		GraphRunResponse response = new GraphRunResponse("node1", "agent1", (MessageDTO) null, null, "", stateData);

		ObjectMapper mapper = StudioJsonSupport.newMapper();
		String json = mapper.writeValueAsString(response);

		JsonNode parsed = new ObjectMapper().readTree(json);
		assertThat(parsed.path("node").asText()).isEqualTo("node1");
		assertThat(parsed.path("state").has("instant")).isTrue();
		assertThat(parsed.path("state").has("localDateTime")).isTrue();
	}

}
