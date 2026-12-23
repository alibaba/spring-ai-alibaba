/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.agent.agentscope;

import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import org.springframework.ai.chat.messages.AbstractMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.content.Media;
import org.springframework.ai.util.JsonHelper;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy.MESSAGE_ID;

/** Convert ordered Spring AI message parts to AgentScope content blocks and back. */
public final class AgentScopeMessageUtils {

	public static final String REASONING_CONTENT_KEY = "reasoning_content";
	private static final JsonHelper JSON = new JsonHelper();

	private AgentScopeMessageUtils() {
	}

	public static List<Msg> toAgentScopeMessages(List<Message> messages) {
		return messages.stream().map(AgentScopeMessageUtils::toAgentScopeMessage).toList();
	}

	public static Msg toAgentScopeMessage(Message message) {
		MsgRole role = MsgRole.valueOf(message.getMessageType().name());
		Map<String, Object> metadata = new HashMap<>(message.getMetadata());
		var builder = Msg.builder().name(role.name().toLowerCase(Locale.ROOT)).role(role);
		if (metadata.get(MESSAGE_ID) instanceof String id && !id.isBlank()) {
			builder.id(id);
		}
		List<MessagePart> parts = message instanceof AbstractMessage m ? m.getParts()
				: List.of(TextPart.of(message.getText()));
		List<ContentBlock> blocks = new ArrayList<>();
		if (metadata.get(REASONING_CONTENT_KEY) instanceof String reasoning
				&& parts.stream().noneMatch(ReasoningPart.class::isInstance)) {
			blocks.add(ThinkingBlock.builder().thinking(reasoning).build());
		}
		parts.forEach(part -> blocks.add(toBlock(part)));
		return builder.metadata(metadata).content(blocks).build();
	}

	private static ContentBlock toBlock(MessagePart part) {
		if (part instanceof TextPart text) {
			return TextBlock.builder().text(text.text()).build();
		}
		if (part instanceof ReasoningPart reasoning) {
			return ThinkingBlock.builder().thinking(Objects.requireNonNullElse(reasoning.text(), reasoning.summary())).build();
		}
		if (part instanceof ToolCallPart call) {
			var tool = call.toolCall();
			return new ToolUseBlock(tool.id(), tool.name(), arguments(tool.id(), tool.arguments()));
		}
		if (part instanceof ToolResultPart result) {
			return new ToolResultBlock(result.id(), result.name(),
					result.content().stream().map(AgentScopeMessageUtils::toBlock).toList(), Map.of(),
					result.isError() ? ToolResultState.ERROR : ToolResultState.SUCCESS);
		}
		if (part instanceof MediaPart media) {
			var value = media.media();
			var mime = value.getMimeType().toString();
			Source source = value.getData() instanceof byte[] bytes
					? new Base64Source(mime, Base64.getEncoder().encodeToString(bytes))
					: new URLSource(URI.create(value.getData().toString()).toString(), mime);
			return switch (value.getMimeType().getType()) {
				case "image" -> new ImageBlock(source);
				case "audio" -> new AudioBlock(source);
				case "video" -> new VideoBlock(source);
				default -> throw new IllegalArgumentException("Unsupported media type " + mime);
			};
		}
		throw new IllegalArgumentException("Unsupported message part " + part.getClass().getSimpleName());
	}

	static Map<String, Object> arguments(String id, String arguments) {
		if (arguments == null || arguments.isBlank()) {
			return Map.of();
		}
		try {
			return Objects.requireNonNull(JSON.fromJsonToMap(arguments));
		}
		catch (RuntimeException ex) {
			throw new IllegalArgumentException("Expected JSON object for tool call " + id, ex);
		}
	}

	public static Message toMessage(Msg msg) {
		if (msg == null) {
			return null;
		}
		return switch (msg.getRole()) {
			case ASSISTANT -> toAssistantMessage(msg);
			case TOOL -> toToolResponseMessage(msg);
			case USER -> UserMessage.builder().parts(parts(msg)).metadata(metadata(msg)).build();
			case SYSTEM -> {
				if (!msg.getContent().stream().allMatch(TextBlock.class::isInstance)) {
					throw new IllegalArgumentException("Unsupported system content for " + msg.getId());
				}
				yield SystemMessage.builder().text(msg.getTextContent()).metadata(metadata(msg)).build();
			}
		};
	}

	public static AssistantMessage toAssistantMessage(Msg msg) {
		if (msg == null) {
			return null;
		}
		var metadata = metadata(msg);
		if (msg.hasContentBlocks(ThinkingBlock.class)) {
			metadata.put(REASONING_CONTENT_KEY, msg.getContentBlocks(ThinkingBlock.class).stream()
					.map(ThinkingBlock::getThinking).collect(Collectors.joining("\n")));
		}
		return AssistantMessage.builder().parts(parts(msg)).properties(metadata).build();
	}

	public static ToolResponseMessage toToolResponseMessage(Msg msg) {
		return msg == null ? null : ToolResponseMessage.builder().parts(parts(msg)).metadata(metadata(msg)).build();
	}

	private static Map<String, Object> metadata(Msg msg) {
		Map<String, Object> metadata = new HashMap<>();
		if (msg.getMetadata() != null) {
			metadata.putAll(msg.getMetadata());
		}
		metadata.put(MESSAGE_ID, msg.getId());
		return metadata;
	}

	private static List<MessagePart> parts(Msg msg) {
		return msg.getContent().stream().map(AgentScopeMessageUtils::toPart).toList();
	}

	private static MessagePart toPart(ContentBlock block) {
		if (block instanceof TextBlock text) {
			return TextPart.of(text.getText());
		}
		if (block instanceof ThinkingBlock thinking) {
			return ReasoningPart.of(thinking.getThinking());
		}
		if (block instanceof ToolUseBlock call) {
			return ToolCallPart.of(new AssistantMessage.ToolCall(call.getId(), "function", call.getName(),
					JSON.toJson(call.getInput() == null ? Map.of() : call.getInput())));
		}
		if (block instanceof ToolResultBlock result) {
			return new ToolResultPart(result.getId(), result.getName(),
					result.getOutput().stream().map(AgentScopeMessageUtils::toPart).toList(),
					result.getState() == ToolResultState.ERROR, null, Map.of());
		}
		if (block instanceof ImageBlock image) {
			return media(image.getSource(), "image");
		}
		if (block instanceof AudioBlock audio) {
			return media(audio.getSource(), "audio");
		}
		if (block instanceof VideoBlock video) {
			return media(video.getSource(), "video");
		}
		throw new IllegalArgumentException("Unsupported AgentScope block " + block.getClass().getSimpleName());
	}

	private static MediaPart media(Source source, String type) {
		if (source instanceof URLSource url) {
			var mime = url.getMimeType() == null ? type + "/*" : url.getMimeType();
			return MediaPart.of(new Media(MimeTypeUtils.parseMimeType(mime), URI.create(url.getUrl())));
		}
		if (source instanceof Base64Source data) {
			return MediaPart.of(new Media(MimeTypeUtils.parseMimeType(data.getMediaType()),
					new ByteArrayResource(Base64.getDecoder().decode(data.getData()))));
		}
		throw new IllegalArgumentException("Unsupported " + type + " source " + source.getClass().getSimpleName());
	}

	@Deprecated
	public static Message toMessage(Event event) {
		return event == null ? null : toMessage(event.getMessage());
	}

	@Deprecated
	public static AssistantMessage toAssistantMessage(Msg msg, EventType eventType) {
		return toAssistantMessage(msg);
	}
}
