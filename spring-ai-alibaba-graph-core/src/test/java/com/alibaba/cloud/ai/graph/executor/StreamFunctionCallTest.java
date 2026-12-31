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

package com.alibaba.cloud.ai.graph.executor;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.stream.LLmNodeAction;
import com.alibaba.cloud.ai.graph.utils.ChatResponseStreamAggregator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.UnknownPart;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeTypeUtils;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Issue #4406 reproduction test:
 * stream tool call chunks should be merged into one complete tool call.
 */
public class StreamFunctionCallTest {

    @Test
    void testStreamingToolCallFragmentsShouldMergeIntoSingleToolCall() throws Exception {
        ChatModel chatModel = createMockChatModelWithSplitToolCallChunks();

        StateGraph stateGraph = new StateGraph(() -> {
            Map<String, com.alibaba.cloud.ai.graph.KeyStrategy> keyStrategyMap = new HashMap<>();
            keyStrategyMap.put("messages", new AppendStrategy());
            return keyStrategyMap;
        }).addNode("llmNode", node_async(new LLmNodeAction(chatModel, "llmNode")))
                .addEdge(START, "llmNode")
                .addEdge("llmNode", END);

        CompiledGraph compiledGraph = stateGraph.compile();

        Map<String, Object> input = new HashMap<>();
        input.put(OverAllState.DEFAULT_INPUT_KEY, "weather in beijing");

        Optional<OverAllState> finalState = compiledGraph.invoke(input);
        assertTrue(finalState.isPresent());

        List<?> messages = finalState.get().value("messages", List.class).orElseThrow();
        assertNotNull(messages);
        assertTrue(!messages.isEmpty());

        Object lastMessage = messages.get(messages.size() - 1);
        assertInstanceOf(AssistantMessage.class, lastMessage);

        AssistantMessage assistantMessage = (AssistantMessage) lastMessage;
        assertTrue(assistantMessage.hasToolCalls());
        assertEquals(1, assistantMessage.getToolCalls().size());

        AssistantMessage.ToolCall toolCall = assistantMessage.getToolCalls().get(0);
        assertEquals("call_1", toolCall.id());
        assertEquals("get_weather", toolCall.name());
        assertEquals("{\"city\":\"Beijing\"}", toolCall.arguments());
    }

	@Test
	void testStreamingToolCallPreservesRepeatedSubstringsPrefixAndWhitespaceFragments() throws Exception {
		ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

		List<ChatResponse> repeatedDigits = List.of(
				toolCallChunk("call_amount", "transfer", "{\"amount\":"),
				toolCallChunk(null, null, "1"),
				toolCallChunk(null, null, "0"),
				toolCallChunk(null, null, "0"),
				toolCallChunk(null, null, "0"),
				toolCallChunk(null, null, "}"));
		String amountArgs = aggregateSingleToolCall(repeatedDigits).arguments();
		assertEquals("{\"amount\":1000}", amountArgs);
		assertEquals(1000, mapper.readTree(amountArgs).get("amount").asInt());

		List<ChatResponse> nestedObject = List.of(
				toolCallChunk("call_filter", "search", "{\"filter\":"),
				toolCallChunk(null, null, "{"),
				toolCallChunk(null, null, "\"x\":1}}"));
		String nestedArgs = aggregateSingleToolCall(nestedObject).arguments();
		assertEquals("{\"filter\":{\"x\":1}}", nestedArgs);
		assertEquals(1, mapper.readTree(nestedArgs).get("filter").get("x").asInt());

		List<ChatResponse> longerPrefixNestedObject = List.of(
				toolCallChunk("call_nested_same", "search", "{\"x\":"),
				toolCallChunk(null, null, "{\"x\":1}}"));
		String repeatedPrefixArgs = aggregateSingleToolCall(longerPrefixNestedObject).arguments();
		assertEquals("{\"x\":{\"x\":1}}", repeatedPrefixArgs);
		assertEquals(1, mapper.readTree(repeatedPrefixArgs).get("x").get("x").asInt());

		List<ChatResponse> nestedArrays = List.of(
				toolCallChunk("call_array", "batch", "["),
				toolCallChunk(null, null, "["),
				toolCallChunk(null, null, "1]]"));
		String arrayArgs = aggregateSingleToolCall(nestedArrays).arguments();
		assertEquals("[[1]]", arrayArgs);
		assertEquals(1, mapper.readTree(arrayArgs).get(0).get(0).asInt());

		List<ChatResponse> longerNestedArray = List.of(
				toolCallChunk("call_array2", "batch", "["),
				toolCallChunk(null, null, "[1]]"));
		String longerArrayArgs = aggregateSingleToolCall(longerNestedArray).arguments();
		assertEquals("[[1]]", longerArrayArgs);
		assertEquals(1, mapper.readTree(longerArrayArgs).get(0).get(0).asInt());

		List<ChatResponse> whitespaceTokens = List.of(
				toolCallChunk("call_msg", "write", "{\"text\":\"hello"),
				toolCallChunk(null, null, " "),
				toolCallChunk(null, null, "world\","),
				toolCallChunk(null, null, "\n"),
				toolCallChunk(null, null, "\"lines\":\"a\\nb\"}"));
		String whitespaceArgs = aggregateSingleToolCall(whitespaceTokens).arguments();
		assertEquals("{\"text\":\"hello world\",\n\"lines\":\"a\\nb\"}", whitespaceArgs);
		var parsedWhitespace = mapper.readTree(whitespaceArgs);
		assertEquals("hello world", parsedWhitespace.get("text").asText());
		assertEquals("a\nb", parsedWhitespace.get("lines").asText());

		List<ChatResponse> repeatedPartialSnapshot = List.of(
				toolCallChunk("call_partial_snap", "lookup", "{\"x\":"),
				toolCallChunk("call_partial_snap", "lookup", "{\"x\":"),
				toolCallChunk("call_partial_snap", "lookup", "{\"x\":1}"));
		String partialSnapArgs = aggregateSingleToolCall(repeatedPartialSnapshot).arguments();
		assertEquals("{\"x\":1}", partialSnapArgs);
		assertEquals(1, mapper.readTree(partialSnapArgs).get("x").asInt());

		List<ChatResponse> cumulativeSnapshots = List.of(
				toolCallChunk("call_snap", "get_weather", "{\"city\":\"Bei"),
				toolCallChunk("call_snap", "get_weather", "{\"city\":\"Beijing\"} "),
				toolCallChunk("call_snap", "get_weather", "{\"city\":\"Beijing\"}"));
		String snapshotArgs = aggregateSingleToolCall(cumulativeSnapshots).arguments();
		assertEquals("{\"city\":\"Beijing\"} ", snapshotArgs);
		assertEquals("Beijing", mapper.readTree(snapshotArgs).get("city").asText());

		List<ChatResponse> leadingSpaceSnapshots = List.of(
				toolCallChunk("call_lead", "lookup", " "),
				toolCallChunk("call_lead", "lookup", "{\"x\":"),
				toolCallChunk("call_lead", "lookup", "{\"x\":1}"));
		String leadingArgs = aggregateSingleToolCall(leadingSpaceSnapshots).arguments();
		assertEquals(" {\"x\":1}", leadingArgs);
		assertEquals(1, mapper.readTree(leadingArgs).get("x").asInt());

		List<ChatResponse> repeatedBraceSnapshot = List.of(
				toolCallChunk("call_brace", "lookup", "{"),
				toolCallChunk("call_brace", "lookup", "{"),
				toolCallChunk("call_brace", "lookup", "{\"x\":1}"));
		String braceArgs = aggregateSingleToolCall(repeatedBraceSnapshot).arguments();
		assertEquals("{\"x\":1}", braceArgs);
		assertEquals(1, mapper.readTree(braceArgs).get("x").asInt());

		List<ChatResponse> invalidPrefixDelta = List.of(
				toolCallChunk("call_invalid_prefix", "batch", " [\""),
				toolCallChunk("call_invalid_prefix", "batch", "[\",\"ok\"]"));
		String invalidPrefixArgs = aggregateSingleToolCall(invalidPrefixDelta).arguments();
		assertEquals(" [\"[\",\"ok\"]", invalidPrefixArgs);
		assertEquals("[", mapper.readTree(invalidPrefixArgs).get(0).asText());
		assertEquals("ok", mapper.readTree(invalidPrefixArgs).get(1).asText());

		List<ChatResponse> partialKeywordSnapshots = List.of(
				toolCallChunk("call_kw", "flag", "{\"ok\":"),
				toolCallChunk("call_kw", "flag", "{\"ok\":tru"),
				toolCallChunk("call_kw", "flag", "{\"ok\":true}"));
		String kwArgs = aggregateSingleToolCall(partialKeywordSnapshots).arguments();
		assertEquals("{\"ok\":true}", kwArgs);
		assertTrue(mapper.readTree(kwArgs).get("ok").asBoolean());

		List<ChatResponse> partialDecimalSnapshots = List.of(
				toolCallChunk("call_dec", "score", "{\"x\":1"),
				toolCallChunk("call_dec", "score", "{\"x\":1."),
				toolCallChunk("call_dec", "score", "{\"x\":1.2}"));
		String decArgs = aggregateSingleToolCall(partialDecimalSnapshots).arguments();
		assertEquals("{\"x\":1.2}", decArgs);
		assertEquals(1.2, mapper.readTree(decArgs).get("x").asDouble());

		List<ChatResponse> invalidKeywordPrefixDelta = List.of(
				toolCallChunk("call_invalid_kw", "batch", " [\""),
				toolCallChunk("call_invalid_kw", "batch", "[\",\"t"),
				toolCallChunk("call_invalid_kw", "batch", "rue\"]"));
		String invalidKwArgs = aggregateSingleToolCall(invalidKeywordPrefixDelta).arguments();
		assertEquals(" [\"[\",\"true\"]", invalidKwArgs);
		assertEquals("true", mapper.readTree(invalidKwArgs).get(1).asText());

		List<ChatResponse> stringTrailingSpaceSnapshot = List.of(
				toolCallChunk("call_str_space", "say", "{\"s\":\"a"),
				toolCallChunk("call_str_space", "say", "{\"s\":\"a "),
				toolCallChunk("call_str_space", "say", "b\"}"));
		String strSpaceArgs = aggregateSingleToolCall(stringTrailingSpaceSnapshot).arguments();
		assertEquals("{\"s\":\"a b\"}", strSpaceArgs);
		assertEquals("a b", mapper.readTree(strSpaceArgs).get("s").asText());

		List<ChatResponse> trailingCharAfterCompleteRoot = List.of(
				toolCallChunk("call_trail_root", "batch", "[\""),
				toolCallChunk("call_trail_root", "batch", "[\",\"]t"),
				toolCallChunk("call_trail_root", "batch", "\"]"));
		String trailingRootArgs = aggregateSingleToolCall(trailingCharAfterCompleteRoot).arguments();
		assertEquals("[\"[\",\"]t\"]", trailingRootArgs);
		assertEquals("]t", mapper.readTree(trailingRootArgs).get(1).asText());

		List<ChatResponse> utf8TrailingChar = List.of(
				toolCallChunk("call_utf8_trail", "echo", "{\"中\":\"😀\"} "),
				toolCallChunk("call_utf8_trail", "echo", "{\"中\":\"😀\"}"));
		String utf8SnapshotArgs = aggregateSingleToolCall(utf8TrailingChar).arguments();
		assertEquals("{\"中\":\"😀\"} ", utf8SnapshotArgs);
		assertEquals("😀", mapper.readTree(utf8SnapshotArgs).get("中").asText());

		List<ChatResponse> malformedPendingKeyword = List.of(
				toolCallChunk("call_bad_kw", "batch", "[\""),
				toolCallChunk("call_bad_kw", "batch", "[\",\",tx"),
				toolCallChunk("call_bad_kw", "batch", "\"]"));
		String badKwArgs = aggregateSingleToolCall(malformedPendingKeyword).arguments();
		assertEquals("[\"[\",\",tx\"]", badKwArgs);
		assertEquals(",tx", mapper.readTree(badKwArgs).get(1).asText());

		List<ChatResponse> unicodeIdeographicSpace = List.of(
				toolCallChunk("call_unicode_ws", "batch", "[\""),
				toolCallChunk("call_unicode_ws", "batch", "\u3000[\"]"));
		String unicodeWsArgs = aggregateSingleToolCall(unicodeIdeographicSpace).arguments();
		assertEquals("[\"\u3000[\"]", unicodeWsArgs);
		assertEquals("\u3000[", mapper.readTree(unicodeWsArgs).get(0).asText());

		List<ChatResponse> nestedDeltaAfterLeadingWhitespace = List.of(
				toolCallChunk("call_nested_ws", "echo", " {\"x\":"),
				toolCallChunk("call_nested_ws", "echo", "{\"x\":1"),
				toolCallChunk("call_nested_ws", "echo", "}}"));
		String nestedWsArgs = aggregateSingleToolCall(nestedDeltaAfterLeadingWhitespace).arguments();
		assertEquals(" {\"x\":{\"x\":1}}", nestedWsArgs);
		assertEquals(1, mapper.readTree(nestedWsArgs).get("x").get("x").asInt());

		List<ChatResponse> cumulativeSnapshotsAfterWhitespaceFirstChunk = List.of(
				toolCallChunk("call_ws_first_snap", "echo", " "),
				toolCallChunk("call_ws_first_snap", "echo", " {\"x\":"),
				toolCallChunk("call_ws_first_snap", "echo", " {\"x\":1"),
				toolCallChunk("call_ws_first_snap", "echo", " {\"x\":1}"));
		String wsFirstSnapArgs = aggregateSingleToolCall(cumulativeSnapshotsAfterWhitespaceFirstChunk).arguments();
		assertEquals(" {\"x\":1}", wsFirstSnapArgs);
		assertEquals(1, mapper.readTree(wsFirstSnapArgs).get("x").asInt());

		List<ChatResponse> cumulativeStringSnapshots = List.of(
				toolCallChunk("call_str_snap", "echo", "\"h"),
				toolCallChunk("call_str_snap", "echo", "\"he"),
				toolCallChunk("call_str_snap", "echo", "\"hello\""));
		String strSnapArgs = aggregateSingleToolCall(cumulativeStringSnapshots).arguments();
		assertEquals("\"hello\"", strSnapArgs);
		assertEquals("hello", mapper.readTree(strSnapArgs).asText());

		List<ChatResponse> emptyStringIncrementalQuotes = List.of(
				toolCallChunk("call_empty_str", "echo", "\""),
				toolCallChunk("call_empty_str", "echo", "\""));
		String emptyStrArgs = aggregateSingleToolCall(emptyStringIncrementalQuotes).arguments();
		assertEquals("\"\"", emptyStrArgs);
		assertEquals("", mapper.readTree(emptyStrArgs).asText());

		List<ChatResponse> growingWhitespaceSnapshots = List.of(
				toolCallChunk("call_grow_ws_snap", "echo", " "),
				toolCallChunk("call_grow_ws_snap", "echo", "  "),
				toolCallChunk("call_grow_ws_snap", "echo", "  {\"x\":"),
				toolCallChunk("call_grow_ws_snap", "echo", "  {\"x\":1"),
				toolCallChunk("call_grow_ws_snap", "echo", "  {\"x\":1}"));
		String growWsArgs = aggregateSingleToolCall(growingWhitespaceSnapshots).arguments();
		assertEquals("  {\"x\":1}", growWsArgs);
		assertEquals(1, mapper.readTree(growWsArgs).get("x").asInt());
	}

	private static AssistantMessage.ToolCall aggregateSingleToolCall(List<ChatResponse> chunks) {
		ChatResponse aggregated = ChatResponseStreamAggregator
				.aggregate(Flux.fromIterable(chunks), false)
				.block();
		assertNotNull(aggregated);
		AssistantMessage output = aggregated.getResult().getOutput();
		assertEquals(1, output.getToolCalls().size());
		return output.getToolCalls().get(0);
	}

	private static ChatResponse toolCallChunk(String id, String name, String arguments) {
		AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(id, "function", name, arguments);
		return new ChatResponse(List.of(new Generation(
				AssistantMessage.builder().content("").toolCalls(List.of(call)).build(),
				ChatGenerationMetadata.NULL)));
	}


	@Test
	void aggregatesIndexedPartsOnceAndPreservesToolSignatures() throws Exception {
		var reason = ReasoningPart.of("reasoning");
		var media = MediaPart.of(Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data("test-image").build());
		var signature = new OpaquePayload("fixture", "signature", "encoded");
		var tool = new ToolCallPart(new AssistantMessage.ToolCall("1", "function", "test", "{}"), signature, Map.of());
		var unknown = new UnknownPart("fixture", "opaque", "{}", null, Map.of());
		var first = AssistantMessage.builder().parts(List.of(StreamingParts.partial(reason, 0),
				StreamingParts.complete(media, 1), StreamingParts.partial(tool, 2))).build();
		var last = AssistantMessage.builder().parts(List.of(StreamingParts.complete(tool, 2),
				StreamingParts.complete(TextPart.of("done"), 3), StreamingParts.complete(unknown, 4))).build();
		var subscriptions = new AtomicInteger();
		var chunks = Flux.just(new ChatResponse(List.of(new Generation(first))),
				new ChatResponse(List.of(new Generation(last))))
				.doOnSubscribe(subscription -> subscriptions.incrementAndGet());
		var graph = new StateGraph(() -> Map.of("messages", new AppendStrategy()))
				.addNode("model", node_async(state -> Map.of("messages", chunks)))
				.addEdge(START, "model").addEdge("model", END).compile();

		var messages = graph.invoke(Map.of()).orElseThrow().<List<?>>value("messages").orElseThrow();
		var parts = assertInstanceOf(AssistantMessage.class, messages.get(0)).getParts();

		assertEquals(1, subscriptions.get());
		assertEquals(5, parts.size());
		assertEquals(reason, parts.get(0));
		assertEquals("test-image", assertInstanceOf(MediaPart.class, parts.get(1)).media().getData());
		assertEquals(tool, parts.get(2));
		assertEquals(TextPart.of("done"), parts.get(3));
		assertEquals(unknown, parts.get(4));
	}

    private static ChatModel createMockChatModelWithSplitToolCallChunks() {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage("fallback"))));
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                AssistantMessage.ToolCall chunk1 = new AssistantMessage.ToolCall("call_1", "function", "get_weather", "");
                AssistantMessage.ToolCall chunk2 = new AssistantMessage.ToolCall(null, "function", null, "{\"city\":\"Bei");
                AssistantMessage.ToolCall chunk3 = new AssistantMessage.ToolCall(null, "function", null, "jing\"}");

                return Flux.just(
                        new ChatResponse(List.of(new Generation(
                                AssistantMessage.builder().content("").toolCalls(List.of(chunk1)).build(),
                                ChatGenerationMetadata.NULL))),
                        new ChatResponse(List.of(new Generation(
                                AssistantMessage.builder().content("").toolCalls(List.of(chunk2)).build(),
                                ChatGenerationMetadata.NULL))),
                        new ChatResponse(List.of(new Generation(
                                AssistantMessage.builder().content("").toolCalls(List.of(chunk3)).build(),
                                ChatGenerationMetadata.NULL)))
                );
            }
        };
    }

}
