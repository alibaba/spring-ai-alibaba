/*
 * Copyright 2024-2026 the original author or authors.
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

package com.alibaba.cloud.ai.a2a.registry.nacos.discovery;

import java.util.List;

import com.alibaba.cloud.ai.graph.agent.a2a.AgentCardWrapper;
import com.alibaba.nacos.api.ai.A2aService;
import com.alibaba.nacos.api.ai.listener.AbstractNacosAgentCardListener;
import com.alibaba.nacos.api.ai.listener.NacosAgentCardEvent;
import com.alibaba.nacos.api.ai.model.a2a.AgentCapabilities;
import com.alibaba.nacos.api.ai.model.a2a.AgentCardDetailInfo;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NacosAgentCardProviderTest {

	@Test
	void shouldKeepMultipleAgentCardsIsolatedOnNacosUpdates() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));
		when(a2aService.getAgentCard("B")).thenReturn(createNacosCard("B", "http://host-b:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		AgentCardWrapper cardA = provider.getAgentCard("A");
		AgentCardWrapper cardB = provider.getAgentCard("B");

		ArgumentCaptor<AbstractNacosAgentCardListener> listenerACaptor = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		ArgumentCaptor<AbstractNacosAgentCardListener> listenerBCaptor = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		verify(a2aService).subscribeAgentCard(eq("A"), listenerACaptor.capture());
		verify(a2aService).subscribeAgentCard(eq("B"), listenerBCaptor.capture());

		NacosAgentCardEvent updateA = mock(NacosAgentCardEvent.class);
		when(updateA.getAgentCard()).thenReturn(createNacosCard("A", "http://host-a-updated:8080/a2a"));
		listenerACaptor.getValue().onEvent(updateA);

		assertThat(cardA.name()).isEqualTo("A");
		assertThat(cardA.url()).isEqualTo("http://host-a-updated:8080/a2a");
		assertThat(cardB.name()).isEqualTo("B");
		assertThat(cardB.url()).isEqualTo("http://host-b:8080/a2a");

		NacosAgentCardEvent updateB = mock(NacosAgentCardEvent.class);
		when(updateB.getAgentCard()).thenReturn(createNacosCard("B", "http://host-b-updated:8080/a2a"));
		listenerBCaptor.getValue().onEvent(updateB);

		assertThat(cardA.name()).isEqualTo("A");
		assertThat(cardA.url()).isEqualTo("http://host-a-updated:8080/a2a");
		assertThat(cardB.name()).isEqualTo("B");
		assertThat(cardB.url()).isEqualTo("http://host-b-updated:8080/a2a");
	}

	@Test
	void shouldCacheAgentCardAndSubscribeOnlyOncePerName() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		AgentCardWrapper first = provider.getAgentCard("A");
		AgentCardWrapper second = provider.getAgentCard("A");

		assertThat(second).isSameAs(first);
		verify(a2aService, times(1)).getAgentCard("A");
		verify(a2aService, times(1)).subscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));
	}

	@Test
	void shouldThrowWhenGetAgentCardCalledWithoutPriorLookup() {
		A2aService a2aService = mock(A2aService.class);
		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		assertThatThrownBy(provider::getAgentCard).isInstanceOf(IllegalStateException.class);
	}

	private static AgentCardDetailInfo createNacosCard(String name, String url) {
		AgentCapabilities capabilities = new AgentCapabilities();
		capabilities.setStreaming(false);
		capabilities.setPushNotifications(false);
		capabilities.setStateTransitionHistory(false);

		AgentCardDetailInfo card = new AgentCardDetailInfo();
		card.setProtocolVersion("0.3.0");
		card.setName(name);
		card.setDescription("Description for " + name);
		card.setVersion("1.0.0");
		card.setUrl(url);
		card.setPreferredTransport("JSONRPC");
		card.setCapabilities(capabilities);
		card.setSkills(List.of());
		card.setDefaultInputModes(List.of("text/plain"));
		card.setDefaultOutputModes(List.of("text/plain"));
		return card;
	}

}
