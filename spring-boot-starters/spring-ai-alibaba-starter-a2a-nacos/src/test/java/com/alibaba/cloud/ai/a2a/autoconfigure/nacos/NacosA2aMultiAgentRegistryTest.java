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

package com.alibaba.cloud.ai.a2a.autoconfigure.nacos;

import com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerAgentCardAutoConfiguration;
import com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerMultiAgentAutoConfiguration;
import com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerRegistryAutoConfiguration;
import com.alibaba.cloud.ai.a2a.core.registry.AgentRegistryService;
import com.alibaba.cloud.ai.a2a.registry.nacos.register.NacosAgentRegistry;
import com.alibaba.nacos.api.ai.A2aService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class NacosA2aMultiAgentRegistryTest {

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(A2aServerMultiAgentAutoConfiguration.class,
				A2aServerAgentCardAutoConfiguration.class, A2aServerRegistryAutoConfiguration.class,
				NacosA2aRegistryAutoConfiguration.class))
		.withBean(A2aService.class, () -> mock(A2aService.class));

	@Test
	void shouldCreateAgentRegistryServiceInMultiAgentMode() {
		this.contextRunner
			.withPropertyValues("spring.ai.alibaba.a2a.server.agents.weather.name=Weather",
					"spring.ai.alibaba.a2a.server.address=127.0.0.1", "spring.ai.alibaba.a2a.server.port=8080")
			.run(context -> {
				assertThat(context).hasSingleBean(NacosAgentRegistry.class);
				assertThat(context).hasSingleBean(AgentRegistryService.class);
			});
	}

}
