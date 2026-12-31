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

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import io.a2a.spec.AgentCapabilities;
import io.a2a.spec.AgentCard;
import io.a2a.spec.AgentInterface;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

class NacosAgentCardWrapperTest {

	@Test
	void urlShouldFallbackToAgentCardUrlWhenPreferredTransportIsMissing() {
		AgentCard agentCard = createAgentCard(null,
				List.of(new AgentInterface("JSONRPC", "http://localhost:8081")));
		NacosAgentCardWrapper wrapper = new NacosAgentCardWrapper(agentCard);

		assertThatNoException().isThrownBy(wrapper::url);
		assertThat(wrapper.url()).isEqualTo("http://localhost:8080");
	}

	@Test
	void urlShouldUseAdditionalInterfaceWithPreferredTransport() {
		AgentCard agentCard = createAgentCard("JSONRPC",
				List.of(new AgentInterface("JSONRPC", "http://localhost:8081")));
		NacosAgentCardWrapper wrapper = new NacosAgentCardWrapper(agentCard);

		assertThat(wrapper.url()).isEqualTo("http://localhost:8081");
	}

	@Test
	void urlShouldNotThrowWhenPollingIndexOverflows() throws Exception {
		List<AgentInterface> interfaces = List.of(new AgentInterface("JSONRPC", "http://localhost:8081"),
				new AgentInterface("JSONRPC", "http://localhost:8082"),
				new AgentInterface("JSONRPC", "http://localhost:8083"));
		AgentCard agentCard = createAgentCard("JSONRPC", interfaces);
		NacosAgentCardWrapper wrapper = new NacosAgentCardWrapper(agentCard);

		Field pollingIndexField = NacosAgentCardWrapper.class.getDeclaredField("pollingIndex");
		pollingIndexField.setAccessible(true);
		((AtomicInteger) pollingIndexField.get(wrapper)).set(Integer.MAX_VALUE);

		Set<String> seenUrls = new HashSet<>();
		for (int i = 0; i < 6; i++) {
			String url = wrapper.url();
			assertThat(url).isIn("http://localhost:8081", "http://localhost:8082", "http://localhost:8083");
			seenUrls.add(url);
		}
		assertThat(seenUrls).containsExactlyInAnyOrder("http://localhost:8081", "http://localhost:8082",
				"http://localhost:8083");
	}

	private AgentCard createAgentCard(String preferredTransport, List<AgentInterface> additionalInterfaces) {
		return new AgentCard.Builder().name("test-agent")
			.description("Test Agent")
			.url("http://localhost:8080")
			.version("1.0.0")
			.protocolVersion("0.3.0")
			.preferredTransport(preferredTransport)
			.defaultInputModes(List.of("text/plain"))
			.defaultOutputModes(List.of("text/plain"))
			.skills(List.of())
			.capabilities(new AgentCapabilities.Builder().streaming(false).build())
			.additionalInterfaces(additionalInterfaces)
			.build();
	}

}
