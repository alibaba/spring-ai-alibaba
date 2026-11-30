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
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for producer/consumer charset contract. The consumer decodes bodies
 * with UTF-8 unconditionally; the producer must therefore always encode with UTF-8,
 * regardless of the JVM default charset (e.g. GBK on Windows).
 */
@ExtendWith(MockitoExtension.class)
class MqProducerManagerCharsetTest {

	private static final String CHINESE_BODY = "{\"title\":\"细胞实验\",\"note\":\"记录温度25℃\"}";

	@Mock
	private Producer producer;

	private MqProducerManager manager;

	@BeforeAll
	static void reportCharset() {
		System.out.println("[charset] default=" + java.nio.charset.Charset.defaultCharset());
	}

	@BeforeEach
	void setUp() {
		manager = new MqProducerManager(new MqConfigProperties());
	}

	@Test
	void send_encodesBodyAsUtf8() throws Exception {
		stubSendReceipt();
		manager.send(producer, message());

		ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
		verify(producer).send(captor.capture());
		assertUtf8Body(captor.getValue());
	}

	@Test
	void sendDelay_encodesBodyAsUtf8() throws Exception {
		stubSendReceipt();
		manager.sendDelay(producer, message(), 60);

		ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
		verify(producer).send(captor.capture());
		assertUtf8Body(captor.getValue());
	}

	@Test
	void sendAsyncWithCallback_encodesBodyAsUtf8() throws Exception {
		stubSendAsync();
		manager.sendAsync(producer, List.of(message()), new SendCallback() {
			@Override
			public void onSuccess(SendResult sendResult) {
			}

			@Override
			public void onError(Throwable e) {
			}
		});

		ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
		verify(producer).sendAsync(captor.capture());
		assertUtf8Body(captor.getValue());
	}

	@Test
	void sendAsyncWithConsumers_encodesBodyAsUtf8() throws Exception {
		stubSendAsync();
		manager.sendAsync(producer, List.of(message()), result -> { }, error -> { });

		ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
		verify(producer).sendAsync(captor.capture());
		assertUtf8Body(captor.getValue());
	}

	private void stubSendReceipt() throws Exception {
		SendReceipt receipt = mock(SendReceipt.class);
		when(receipt.getMessageId()).thenReturn(mock(org.apache.rocketmq.client.apis.message.MessageId.class));
		when(producer.send(any(Message.class))).thenReturn(receipt);
	}

	private void stubSendAsync() throws Exception {
		SendReceipt receipt = mock(SendReceipt.class);
		when(receipt.getMessageId()).thenReturn(mock(org.apache.rocketmq.client.apis.message.MessageId.class));
		when(producer.sendAsync(any(Message.class)))
			.thenReturn(CompletableFuture.completedFuture(receipt));
	}

	private MqMessage message() {
		return MqMessage.builder()
			.topic("test-topic")
			.tag("test-tag")
			.keys(List.of("test-key"))
			.body(CHINESE_BODY)
			.build();
	}

	private void assertUtf8Body(Message message) throws Exception {
		ByteBuffer body = message.getBody();
		byte[] actual = new byte[body.remaining()];
		body.get(actual);
		assertArrayEquals(CHINESE_BODY.getBytes(StandardCharsets.UTF_8), actual,
				"MQ body must be UTF-8 encoded regardless of JVM default charset");
		assertEquals(CHINESE_BODY, new String(actual, StandardCharsets.UTF_8));
	}

}
