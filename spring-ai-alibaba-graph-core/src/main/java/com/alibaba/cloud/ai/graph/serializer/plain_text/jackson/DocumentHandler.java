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
package com.alibaba.cloud.ai.graph.serializer.plain_text.jackson;

import com.alibaba.cloud.ai.graph.serializer.MessagePartsCodec;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.content.Media;
import org.springframework.ai.document.Document;

import java.io.IOException;
import java.util.List;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.WritableTypeId;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;

import static com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SerializationHelper.PARTS_FIELD;
import static com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SerializationHelper.deserializeMetadata;
import static com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SerializationHelper.serializeMetadata;

public interface DocumentHandler {

	enum Field {

		ID("id"), TEXT("text"), MEDIA("media"), SCORE("score");

		final String name;

		Field(String name) {
			this.name = name;
		}

	}

	class Serializer extends StdSerializer<Document> {

		public Serializer() {
			super(Document.class);
		}

		@Override
		public void serialize(Document document, JsonGenerator gen, SerializerProvider provider) throws IOException {
			gen.writeStartObject();
			serializeFields(document, gen, provider);
			gen.writeEndObject();
		}

		@Override
		public void serializeWithType(Document document, JsonGenerator gen, SerializerProvider provider, TypeSerializer typeSer) throws IOException {
			WritableTypeId typeIdDef = typeSer.writeTypePrefix(gen, typeSer.typeId(document, JsonToken.START_OBJECT));
			serializeFields(document, gen, provider);
			typeSer.writeTypeSuffix(gen, typeIdDef);
		}

		private void serializeFields(Document document, JsonGenerator gen, SerializerProvider provider) throws IOException {
			gen.writeStringField(Field.ID.name, document.getId());
			gen.writeStringField(Field.TEXT.name, document.getText());

			// Use the same media encoding as message checkpoints for both bytes and URLs.
			if (document.getMedia() != null) {
				gen.writeFieldName(PARTS_FIELD);
				gen.writeRawValue(MessagePartsCodec.write(List.of(MediaPart.of(document.getMedia()))));
			}

			// Serialize score field
			if (document.getScore() != null) {
				gen.writeNumberField(Field.SCORE.name, document.getScore());
			}
			serializeMetadata(gen, provider, document.getMetadata());
		}
	}

	class Deserializer extends StdDeserializer<Document> {

		protected Deserializer() {
			super(Document.class);
		}

		@Override
		public Document deserialize(JsonParser jsonParser, DeserializationContext ctxt) throws IOException {
			var mapper = (ObjectMapper) jsonParser.getCodec();
			ObjectNode node = mapper.readTree(jsonParser);

			var id = node.get(Field.ID.name).asText();
			var text = node.path(Field.TEXT.name).asText(null);
			var metadata = deserializeMetadata(mapper, node);

			Media media = null;
			if (node.hasNonNull(PARTS_FIELD)) {
				var parts = MessagePartsCodec.read(node.get(PARTS_FIELD).toString());
				if (parts.size() != 1 || !(parts.get(0) instanceof MediaPart part)) {
					throw new IOException("Expected a single media part for a document");
				}
				media = part.media();
			}
			else if (node.hasNonNull(Field.MEDIA.name)) {
				// Keep the original read path for checkpoints using the media field.
				media = mapper.treeToValue(node.get(Field.MEDIA.name), Media.class);
			}

			// Deserialize score field
			Double score = null;
			if (node.has(Field.SCORE.name) && !node.get(Field.SCORE.name).isNull()) {
				score = node.get(Field.SCORE.name).asDouble();
			}
			return Document.builder().id(id).text(text).media(media).metadata(metadata).score(score).build();
		}

	}

}
