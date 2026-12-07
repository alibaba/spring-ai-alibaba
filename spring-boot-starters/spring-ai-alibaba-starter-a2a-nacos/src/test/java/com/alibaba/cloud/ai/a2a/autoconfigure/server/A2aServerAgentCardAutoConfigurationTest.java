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

package com.alibaba.cloud.ai.a2a.autoconfigure.server;

import com.alibaba.cloud.ai.graph.agent.Agent;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import io.a2a.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class A2aServerAgentCardAutoConfigurationTest {

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(A2aServerAgentCardAutoConfiguration.class))
		.withPropertyValues("spring.ai.alibaba.a2a.server.address=127.0.0.1", "spring.ai.alibaba.a2a.server.port=8080");

	@Test
	void shouldUseAgentDescriptionWhenCardDescriptionIsNotConfigured() {
		ReactAgent agent = mock(ReactAgent.class);
		when(agent.name()).thenReturn("weather-agent");
		when(agent.description()).thenReturn("Provides weather forecasts");

		this.contextRunner.withBean(Agent.class, () -> agent).run(context -> {
			assertThat(context).hasSingleBean(AgentCard.class);
			AgentCard card = context.getBean(AgentCard.class);
			assertThat(card.name()).isEqualTo("weather-agent");
			assertThat(card.description()).isEqualTo("Provides weather forecasts");
		});
	}

	@Test
	void shouldFallbackToAgentNameWhenAgentDescriptionIsEmpty() {
		ReactAgent agent = mock(ReactAgent.class);
		when(agent.name()).thenReturn("weather-agent");
		when(agent.description()).thenReturn("");

		this.contextRunner.withBean(Agent.class, () -> agent).run(context -> {
			assertThat(context).hasSingleBean(AgentCard.class);
			AgentCard card = context.getBean(AgentCard.class);
			assertThat(card.description()).isEqualTo("weather-agent");
		});
	}

	@Test
	void shouldPreferConfiguredCardDescriptionOverAgentDescription() {
		ReactAgent agent = mock(ReactAgent.class);
		when(agent.name()).thenReturn("weather-agent");
		when(agent.description()).thenReturn("Provides weather forecasts");

		this.contextRunner.withBean(Agent.class, () -> agent)
			.withPropertyValues("spring.ai.alibaba.a2a.server.card.description=Configured card description")
			.run(context -> {
				assertThat(context).hasSingleBean(AgentCard.class);
				AgentCard card = context.getBean(AgentCard.class);
				assertThat(card.description()).isEqualTo("Configured card description");
			});
	}

}
