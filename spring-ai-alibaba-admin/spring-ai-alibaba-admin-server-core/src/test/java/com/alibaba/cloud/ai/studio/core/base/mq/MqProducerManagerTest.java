/*
 * Copyright 2025 the original author or authors.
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

package com.alibaba.cloud.ai.studio.core.base.mq;

import com.alibaba.cloud.ai.studio.core.config.MqConfigProperties;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageId;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class MqProducerManagerTest {

	@ParameterizedTest
	@ValueSource(strings = { "sync", "delay", "async", "consumers" })
	void shouldEncodeLessonMessagesAsUtf8ForEverySendApi(String operation) throws Exception {
		String body = "{\"title\":\"细胞实验\",\"text\":\"记录温度25℃\"}";
		MqMessage message = MqMessage.builder()
			.topic("lesson-index")
			.tag("index")
			.keys(List.of("lesson-one"))
			.body(body)
			.build();
		MqConfigProperties config = new MqConfigProperties();
		config.setSendMessageTimeoutMs(3000);
		MqProducerManager manager = new MqProducerManager(config);
		Producer producer = mock(Producer.class);
		SendReceipt receipt = mock(SendReceipt.class);
		MessageId id = mock(MessageId.class);
		when(id.toString()).thenReturn("lesson-message");
		when(receipt.getMessageId()).thenReturn(id);
		when(producer.send(any(Message.class))).thenReturn(receipt);
		when(producer.sendAsync(any(Message.class))).thenReturn(CompletableFuture.completedFuture(receipt));
		SendCallback callback = mock(SendCallback.class);
		switch (operation) {
			case "sync" -> manager.send(producer, message);
			case "delay" -> manager.sendDelay(producer, message, 10);
			case "async" -> manager.sendAsync(producer, List.of(message), callback);
			case "consumers" ->
				manager.sendAsync(producer, List.of(message), result -> callback.onSuccess(result), callback::onError);
		}
		ArgumentCaptor<Message> captured = ArgumentCaptor.forClass(Message.class);
		if (operation.equals("sync") || operation.equals("delay")) {
			verify(producer).send(captured.capture());
		}
		else {
			verify(producer).sendAsync(captured.capture());
			verify(callback).onSuccess(any(SendResult.class));
			verify(callback, never()).onError(any());
		}
		ByteBuffer buffer = captured.getValue().getBody();
		byte[] bytes = new byte[buffer.remaining()];
		buffer.get(bytes);
		assertThat(bytes).isEqualTo(body.getBytes(StandardCharsets.UTF_8));
		assertThat(StandardCharsets.UTF_8.decode(ByteBuffer.wrap(bytes)).toString()).isEqualTo(body);
		assertThat(captured.getValue().getTopic()).isEqualTo("lesson-index");
		assertThat(captured.getValue().getKeys()).containsExactly("lesson-one");
	}

}
