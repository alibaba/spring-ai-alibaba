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
package com.alibaba.cloud.ai.graph.utils;

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStateValues;

import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.HashMap;
import java.util.Map;

/**
 * Utility class for object serialization and deep copying operations.
 */
public class SerializationUtils {
	private static final Logger log = LoggerFactory.getLogger(SerializationUtils.class);

	// Jackson ObjectMapper for serialization
	private static final ObjectMapper objectMapper = createObjectMapper();

	private static ObjectMapper createObjectMapper() {
		ObjectMapper mapper = new ObjectMapper();
		SimpleModule module = new SimpleModule();
		SpringAIJacksonStateSerializer.registerMessageHandlers(module);
		mapper.registerModule(module);
		return mapper;
	}

	private SerializationUtils() {
		// Utility class - prevent instantiation
	}

	/**
	 * Deep copy a Map, recursively handling all nested collections and Maps
	 *
	 * @param original the original Map object
	 * @return the deep copied Map object, returns null if the original object is null
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> deepCopyMap(Map<String, Object> original) {
		if (original == null) {
			return null;
		}
		if (original instanceof CheckpointStateValues) {
			return CheckpointStateValues.copy(original, SerializationUtils::deepCopyValue);
		}

		// Preserve the original Map type if it's not a standard Map implementation
		// This handles cases like fastjson2's JSONObject (which extends LinkedHashMap)
		Map<String, Object> copy;
		try {
			// Try to create an instance of the same class
			var constructor = original.getClass().getDeclaredConstructor();
			constructor.setAccessible(true);  // Handle non-public constructors
			Object instance = constructor.newInstance();
			if (!(instance instanceof Map)) {
				throw new IllegalStateException("Constructor did not produce a Map instance: " + original.getClass().getName());
			}
			copy = (Map<String, Object>) instance;
			log.debug("Successfully preserved Map type: {}", original.getClass().getName());
		} catch (Exception e) {
			// If instantiation fails, fall back to HashMap
			log.debug("Could not preserve Map type {}, falling back to HashMap: {}", 
				original.getClass().getName(), e.getMessage());
			copy = new HashMap<>();
		}
		
		for (Map.Entry<String, Object> entry : original.entrySet()) {
			copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
		}
		return copy;
	}

	/**
	 * Recursively deep copy values of any type
	 *
	 * @param value the value that needs to be deep copied
	 * @return the deep copied value
	 */
	@SuppressWarnings("unchecked")
	public static Object deepCopyValue(Object value) {
		if (value == null) {
			return null;
		}

		// Handle primitive types and immutable objects
		if (value instanceof String || value instanceof Number ||
			value instanceof Boolean || value instanceof Character) {
			return value;
		}

		// Handle UserMessage
		if (value instanceof UserMessage userMessage) {
			return userMessage.mutate().metadata(deepCopyMap(userMessage.getMetadata())).build();
		}

		// Handle SystemMessage
		if (value instanceof SystemMessage systemMessage) {
			return systemMessage.mutate().metadata(deepCopyMap(systemMessage.getMetadata())).build();
		}

		// Handle Map
		if (value instanceof Map) {
			return deepCopyMap((Map<String, Object>) value);
		}

		// Handle List
		if (value instanceof java.util.List) {
			java.util.List<Object> originalList = (java.util.List<Object>) value;
			java.util.List<Object> copyList = new java.util.ArrayList<>();
			for (Object item : originalList) {
				copyList.add(deepCopyValue(item));
			}
			return copyList;
		}

		// Handle Set
		if (value instanceof java.util.Set) {
			java.util.Set<Object> originalSet = (java.util.Set<Object>) value;
			java.util.Set<Object> copySet = new java.util.HashSet<>();
			for (Object item : originalSet) {
				copySet.add(deepCopyValue(item));
			}
			return copySet;
		}

        // Handle arrays (both object arrays like String[] and primitive arrays like
        // int[], float[], double[], byte[], ...). Using java.lang.reflect.Array preserves
        // the original component type and avoids casting a primitive array to Object[],
        // which throws ClassCastException (e.g. [F cannot be cast to [Ljava.lang.Object;).
        // Primitive elements are immutable and returned as-is by the recursive call, so a
        // single element-wise loop is a correct deep copy for both array kinds.
        if (value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            Object copyArray = java.lang.reflect.Array.newInstance(value.getClass().getComponentType(), length);
            if (value.getClass().getComponentType().isPrimitive()) {
                System.arraycopy(value, 0, copyArray, 0, length);
                return copyArray;
            }
            for (int i = 0; i < length; i++) {
                java.lang.reflect.Array.set(copyArray, i, deepCopyValue(java.lang.reflect.Array.get(value, i)));
            }
			return copyArray;
		}

		// For other complex objects, try using Jackson serialization
		// If it fails, return the original object (shallow copy)
		if (value instanceof Message) {
			return deepCopyMessage((Message) value);
		}
		try {
			String json = objectMapper.writeValueAsString(value);
			return objectMapper.readValue(json, value.getClass());
		} catch (Exception e) {
			// If serialization fails, log a warning and return the original object (shallow copy)
			log.debug("Could not deep copy object of type " +
				value.getClass().getName() + ", using shallow copy instead: " + e.getMessage());
			return value;
		}
	}

	/**
	 * Deep copy a Spring AI Message by extracting its content and reconstructing it.
	 * Jackson serialization of Spring AI Message subtypes often fails because
	 * they lack proper deserialization creators. Instead of falling back to shallow copy
	 * (which shares the internal list references and causes state corruption), we
	 * manually reconstruct a new instance with copied content.
	 */
	private static Object deepCopyMessage(Message message) {
		if (message instanceof UserMessage userMessage) {
			return userMessage.copy();
		}
		if (message instanceof SystemMessage systemMessage) {
			return systemMessage.copy();
		}
		if (message instanceof AssistantMessage assistantMessage) {
			AssistantMessage.Builder builder = AssistantMessage.builder().content(assistantMessage.getText());
			if (assistantMessage.getMetadata() != null) {
				builder.properties(new HashMap<>(assistantMessage.getMetadata()));
			}
			// ToolCall is an immutable record, so copying the list is a deep copy
			if (assistantMessage.getToolCalls() != null) {
				builder.toolCalls(new java.util.ArrayList<>(assistantMessage.getToolCalls()));
			}
			if (assistantMessage.getMedia() != null) {
				builder.media(new java.util.ArrayList<>(assistantMessage.getMedia()));
			}
			return builder.build();
		}
		// For other Message subtypes, fall back to Jackson serialization
		try {
			String json = objectMapper.writeValueAsString(message);
			return objectMapper.readValue(json, message.getClass());
		} catch (Exception e) {
			log.debug("Could not deep copy message of type {}, using shallow copy: {}",
				message.getClass().getName(), e.getMessage());
			return message;
		}
	}
}
