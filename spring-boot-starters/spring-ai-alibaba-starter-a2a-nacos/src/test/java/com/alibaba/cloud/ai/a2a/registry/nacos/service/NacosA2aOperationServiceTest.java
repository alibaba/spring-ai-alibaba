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

package com.alibaba.cloud.ai.a2a.registry.nacos.service;

import java.util.List;

import com.alibaba.cloud.ai.a2a.autoconfigure.A2aServerProperties;
import com.alibaba.cloud.ai.a2a.registry.nacos.properties.NacosA2aProperties;
import com.alibaba.cloud.ai.a2a.registry.nacos.register.NacosA2aRegistryProperties;
import com.alibaba.nacos.api.ai.A2aService;
import com.alibaba.nacos.api.ai.model.a2a.AgentEndpoint;
import io.a2a.spec.AgentCapabilities;
import io.a2a.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class NacosA2aOperationServiceTest {

	@Test
	void registerAgentUsesCardUrlPathForMultiAgent() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		A2aServerProperties serverProperties = createServerProperties();
		NacosA2aOperationService service = new NacosA2aOperationService(a2aService, new NacosA2aProperties(),
				serverProperties, new NacosA2aRegistryProperties(), true);

		AgentCard card = createAgentCard("weather", "http://127.0.0.1:8080/a2a/weather");
		service.registerAgent(card);

		ArgumentCaptor<AgentEndpoint> endpointCaptor = ArgumentCaptor.forClass(AgentEndpoint.class);
		verify(a2aService).registerAgentEndpoint(eq("weather"), endpointCaptor.capture());
		assertThat(endpointCaptor.getValue().getPath()).isEqualTo("/a2a/weather");
		assertThat(endpointCaptor.getValue().getAddress()).isEqualTo("127.0.0.1");
		assertThat(endpointCaptor.getValue().getPort()).isEqualTo(8080);
	}

	@Test
	void registerAgentUsesMessageUrlForSingleAgent() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		A2aServerProperties serverProperties = createServerProperties();
		NacosA2aOperationService service = new NacosA2aOperationService(a2aService, new NacosA2aProperties(),
				serverProperties, new NacosA2aRegistryProperties());

		AgentCard card = createAgentCard("single-agent", "http://127.0.0.1:8080/a2a");
		service.registerAgent(card);

		ArgumentCaptor<AgentEndpoint> endpointCaptor = ArgumentCaptor.forClass(AgentEndpoint.class);
		verify(a2aService).registerAgentEndpoint(eq("single-agent"), endpointCaptor.capture());
		assertThat(endpointCaptor.getValue().getPath()).isEqualTo("/a2a");
	}

	@Test
	void registerAgentKeepsEscapedCharactersInCardUrlPath() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		A2aServerProperties serverProperties = createServerProperties();
		NacosA2aOperationService service = new NacosA2aOperationService(a2aService, new NacosA2aProperties(),
				serverProperties, new NacosA2aRegistryProperties(), true);

		AgentCard card = createAgentCard("weather", "http://127.0.0.1:8080/a2a/acme%2Fweather%20cn");
		service.registerAgent(card);

		ArgumentCaptor<AgentEndpoint> endpointCaptor = ArgumentCaptor.forClass(AgentEndpoint.class);
		verify(a2aService).registerAgentEndpoint(eq("weather"), endpointCaptor.capture());
		assertThat(endpointCaptor.getValue().getPath()).isEqualTo("/a2a/acme%2Fweather%20cn");
	}

	@Test
	void registerAgentUsesLocalMessageUrlWhenSingleAgentCardAdvertisesPublicPath() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		A2aServerProperties serverProperties = createServerProperties();
		NacosA2aOperationService service = new NacosA2aOperationService(a2aService, new NacosA2aProperties(),
				serverProperties, new NacosA2aRegistryProperties());

		AgentCard card = createAgentCard("single-agent", "https://gateway.example.com/public/a2a");
		service.registerAgent(card);

		ArgumentCaptor<AgentEndpoint> endpointCaptor = ArgumentCaptor.forClass(AgentEndpoint.class);
		verify(a2aService).registerAgentEndpoint(eq("single-agent"), endpointCaptor.capture());
		assertThat(endpointCaptor.getValue().getPath()).isEqualTo("/a2a");
		assertThat(endpointCaptor.getValue().getAddress()).isEqualTo("127.0.0.1");
		assertThat(endpointCaptor.getValue().getPort()).isEqualTo(8080);
	}

	@Test
	void registerAgentUsesConfiguredMessageUrlWhenSingleAgentCardAdvertisesPublicPath() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		A2aServerProperties serverProperties = createServerProperties();
		serverProperties.setMessageUrl("/internal/a2a");
		NacosA2aOperationService service = new NacosA2aOperationService(a2aService, new NacosA2aProperties(),
				serverProperties, new NacosA2aRegistryProperties());

		AgentCard card = createAgentCard("single-agent", "https://gateway.example.com/public/a2a");
		service.registerAgent(card);

		ArgumentCaptor<AgentEndpoint> endpointCaptor = ArgumentCaptor.forClass(AgentEndpoint.class);
		verify(a2aService).registerAgentEndpoint(eq("single-agent"), endpointCaptor.capture());
		assertThat(endpointCaptor.getValue().getPath()).isEqualTo("/internal/a2a");
	}

	private static A2aServerProperties createServerProperties() {
		A2aServerProperties props = new A2aServerProperties();
		props.setAddress("127.0.0.1");
		props.setPort(8080);
		return props;
	}

	private static AgentCard createAgentCard(String name, String url) {
		return new AgentCard.Builder().name(name)
			.description("Test Agent")
			.url(url)
			.version("1.0.0")
			.protocolVersion("0.3.0")
			.preferredTransport("JSONRPC")
			.defaultInputModes(List.of("text/plain"))
			.defaultOutputModes(List.of("text/plain"))
			.skills(List.of())
			.capabilities(new AgentCapabilities.Builder().streaming(false).build())
			.build();
	}

}
