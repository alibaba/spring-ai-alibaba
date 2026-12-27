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
package com.alibaba.cloud.ai.graph.node;

import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.OverAllState;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ParameterParsingNodeJsonTest {

	private static final String JSON = "{\"is_success\":true,\"data\":{\"snippet\":\"before ```json {\\\"k\\\":1} ``` after\"},\"reason\":\"ok\"}";

	@Test
	void preservesBackticksInPlainJson() throws Exception {
		assertSnippet(JSON);
	}

	@Test
	void preservesBackticksInsideAFencedResponse() throws Exception {
		assertSnippet("  \n```json\n" + JSON + "\n```\n  ");
	}

	@Test
	void acceptsUnlabeledFencesAndInternalWhitespace() throws Exception {
		assertSnippet("```\r\n  " + JSON + "  \r\n```");
	}

	@Test
	void stillRejectsInvalidOrUnsupportedResponses() throws Exception {
		for (String invalid : List.of("not JSON", "```json\n{\n```", "```JSON\n" + JSON + "\n```")) {
			assertEquals(Map.of("success", false, "reason",
					"ChatClient successfully returned, but the returned json is invalid."), apply(invalid));
		}
	}

	private void assertSnippet(String response) throws Exception {
		assertEquals(Map.of("success", true, "reason", "success", "data",
				Map.of("snippet", "before ```json {\"k\":1} ``` after")), apply(response));
	}

	private Map<String, Object> apply(String response) throws Exception {
		ChatClient client = ChatClient
			.create(prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage(response)))));
		return ParameterParsingNode.builder()
			.chatClient(client)
			.inputText("Return the snippet")
			.instruction("Keep the original snippet")
			.parameters(List.of(ParameterParsingNode.param("snippet", "String", "The original snippet")))
			.successKey("success")
			.dataKey("data")
			.reasonKey("reason")
			.build()
			.apply(new OverAllState());
	}

}
