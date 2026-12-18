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
import com.alibaba.cloud.ai.a2a.core.route.MultiAgentRequestRouter;
import com.alibaba.cloud.ai.a2a.core.server.JsonRpcA2aRequestHandler;
import com.alibaba.cloud.ai.a2a.registry.nacos.properties.NacosA2aProperties;
import com.alibaba.cloud.ai.a2a.registry.nacos.register.NacosA2aRegistryProperties;
import com.alibaba.nacos.api.ai.A2aService;
import com.alibaba.nacos.api.ai.model.a2a.AgentEndpoint;
import io.a2a.server.requesthandlers.JSONRPCHandler;
import io.a2a.server.requesthandlers.RequestHandler;
import io.a2a.spec.AgentCapabilities;
import io.a2a.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class NacosA2aOperationServiceTest {

	@Test
	void registerAgentUsesLocalRouteOfAgentKeyForMultiAgent() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		MultiAgentRequestRouter router = new MultiAgentRequestRouter();
		NacosA2aOperationService service = createMultiAgentService(a2aService, router);

		AgentCard card = createAgentCard("Weather", "http://127.0.0.1:8080/a2a/weather");
		serve(router, "weather", card);
		service.registerAgent(card);

		ArgumentCaptor<AgentEndpoint> endpointCaptor = ArgumentCaptor.forClass(AgentEndpoint.class);
		verify(a2aService).registerAgentEndpoint(eq("Weather"), endpointCaptor.capture());
		assertThat(endpointCaptor.getValue().getPath()).isEqualTo("/a2a/weather");
		assertThat(endpointCaptor.getValue().getAddress()).isEqualTo("127.0.0.1");
		assertThat(endpointCaptor.getValue().getPort()).isEqualTo(8080);
	}

	@Test
	void registerAgentUsesLocalRouteWhenMultiAgentCardUrlIsOverridden() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		MultiAgentRequestRouter router = new MultiAgentRequestRouter();
		NacosA2aOperationService service = createMultiAgentService(a2aService, router);

		AgentCard card = createAgentCard("Weather", "https://gateway.example.com/public/acme%2Fweather%20cn");
		serve(router, "weather", card);
		serve(router, "translate", createAgentCard("Translate", "http://127.0.0.1:8080/a2a/translate"));
		service.registerAgent(card);

		assertThat(registeredPaths(a2aService, "Weather")).containsExactly("/a2a/weather");
	}

	@Test
	void registerAgentEncodesAgentKeyInLocalRoute() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		MultiAgentRequestRouter router = new MultiAgentRequestRouter();
		NacosA2aOperationService service = createMultiAgentService(a2aService, router);

		AgentCard card = createAgentCard("Weather", "https://gateway.example.com/public/weather");
		serve(router, "acme/weather cn", card);
		service.registerAgent(card);

		assertThat(registeredPaths(a2aService, "Weather")).containsExactly("/a2a/acme%2Fweather%20cn");
	}

	@Test
	void registerAgentUsesOwnLocalRouteWhenAgentsShareCardName() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		MultiAgentRequestRouter router = new MultiAgentRequestRouter();
		NacosA2aOperationService service = createMultiAgentService(a2aService, router);

		AgentCard first = createAgentCard("Weather", "https://gateway.example.com/public/weather");
		AgentCard second = createAgentCard("Weather", "https://gateway.example.com/public/weather");
		serve(router, "weather-cn", first);
		serve(router, "weather-us", second);
		service.registerAgent(first);
		service.registerAgent(second);

		assertThat(registeredPaths(a2aService, "Weather")).containsExactly("/a2a/weather-cn", "/a2a/weather-us");
	}

	@Test
	void registerAgentFindsLocalRouteByNameForCopyOfServedCard() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		MultiAgentRequestRouter router = new MultiAgentRequestRouter();
		NacosA2aOperationService service = createMultiAgentService(a2aService, router);

		serve(router, "weather", createAgentCard("Weather", "https://gateway.example.com/public/weather"));
		serve(router, "translate", createAgentCard("Translate", "http://127.0.0.1:8080/a2a/translate"));
		service.registerAgent(createAgentCard("Weather", "https://gateway.example.com/public/weather"));

		assertThat(registeredPaths(a2aService, "Weather")).containsExactly("/a2a/weather");
	}

	@Test
	void registerAgentKeepsEscapedCardUrlPathWhenNoLocalHandlerServesCard() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		MultiAgentRequestRouter router = new MultiAgentRequestRouter();
		NacosA2aOperationService service = createMultiAgentService(a2aService, router);

		serve(router, "translate", createAgentCard("Translate", "http://127.0.0.1:8080/a2a/translate"));
		service.registerAgent(createAgentCard("Weather", "http://127.0.0.1:8080/custom/acme%2Fweather%20cn"));

		assertThat(registeredPaths(a2aService, "Weather")).containsExactly("/custom/acme%2Fweather%20cn");
	}

	@Test
	void registerAgentUsesMessageUrlWhenUnservedCardUrlHasNoPath() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		NacosA2aOperationService service = createMultiAgentService(a2aService, new MultiAgentRequestRouter());

		service.registerAgent(createAgentCard("Weather", "https://gateway.example.com"));

		assertThat(registeredPaths(a2aService, "Weather")).containsExactly("/a2a");
	}

	@Test
	void registerAgentUsesMessageUrlWhenMultiAgentRouterIsAbsent() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		NacosA2aOperationService service = createMultiAgentService(a2aService, null);

		service.registerAgent(createAgentCard("single-agent", "https://gateway.example.com/public/a2a"));

		assertThat(registeredPaths(a2aService, "single-agent")).containsExactly("/a2a");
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

	private static NacosA2aOperationService createMultiAgentService(A2aService a2aService,
			MultiAgentRequestRouter router) {
		return new NacosA2aOperationService(a2aService, new NacosA2aProperties(), createServerProperties(),
				new NacosA2aRegistryProperties(), router);
	}

	/**
	 * Register a real handler for the card under the given key, as the multi-agent
	 * auto-configuration does.
	 */
	private static void serve(MultiAgentRequestRouter router, String agentKey, AgentCard card) {
		router.registerHandler(agentKey,
				new JsonRpcA2aRequestHandler(new JSONRPCHandler(card, mock(RequestHandler.class))));
	}

	private static List<String> registeredPaths(A2aService a2aService, String agentName) throws Exception {
		ArgumentCaptor<AgentEndpoint> endpointCaptor = ArgumentCaptor.forClass(AgentEndpoint.class);
		verify(a2aService, atLeastOnce()).registerAgentEndpoint(eq(agentName), endpointCaptor.capture());
		return endpointCaptor.getAllValues().stream().map(AgentEndpoint::getPath).toList();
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
