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
import com.alibaba.cloud.ai.a2a.registry.nacos.register.NacosAgentRegistry;
import com.alibaba.cloud.ai.a2a.registry.nacos.service.NacosA2aOperationService;
import com.alibaba.nacos.api.ai.A2aService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class NacosA2aRegistryAutoConfigurationTest {

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(A2aServerAgentCardAutoConfiguration.class,
				NacosA2aRegistryAutoConfiguration.class))
		.withBean(A2aService.class, () -> mock(A2aService.class))
		.withPropertyValues("spring.ai.alibaba.a2a.server.address=127.0.0.1", "spring.ai.alibaba.a2a.server.port=8080");

	@Test
	void shouldNotCreateRegistryBeansWhenRegistryDisabled() {
		this.contextRunner.withPropertyValues("spring.ai.alibaba.a2a.nacos.registry.enabled=false").run(context -> {
			assertThat(context).doesNotHaveBean(NacosAgentRegistry.class);
			assertThat(context).doesNotHaveBean(NacosA2aOperationService.class);

			ConditionEvaluationReport report = ConditionEvaluationReport.get(context.getBeanFactory());
			ConditionEvaluationReport.ConditionAndOutcomes outcomes = report.getConditionAndOutcomesBySource()
				.get(NacosA2aRegistryAutoConfiguration.class.getName());
			assertThat(outcomes).isNotNull();
			assertThat(outcomes)
				.anySatisfy(outcome -> assertThat(outcome.getOutcome().getMessage())
					.contains("spring.ai.alibaba.a2a.nacos.registry.enabled=true")
					.doesNotContain("..enabled"));
		});
	}

	@Test
	void shouldNotCreateRegistryBeansWhenDisabledInMockEnvironment() {
		MockEnvironment environment = new MockEnvironment()
			.withProperty("spring.ai.alibaba.a2a.nacos.registry.enabled", "false")
			.withProperty("spring.ai.alibaba.a2a.server.address", "127.0.0.1")
			.withProperty("spring.ai.alibaba.a2a.server.port", "8080");
		try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
			context.setEnvironment(environment);
			context.registerBean(A2aService.class, () -> mock(A2aService.class));
			context.register(A2aServerAgentCardAutoConfiguration.class, NacosA2aRegistryAutoConfiguration.class);
			context.refresh();

			assertThat(context.getBeansOfType(NacosAgentRegistry.class)).isEmpty();
			assertThat(context.getBeansOfType(NacosA2aOperationService.class)).isEmpty();
		}
	}

	@Test
	void shouldCreateRegistryBeansByDefault() {
		this.contextRunner.run(context -> {
			assertThat(context).hasSingleBean(NacosAgentRegistry.class);
			assertThat(context).hasSingleBean(NacosA2aOperationService.class);
		});
	}

	@Test
	void shouldCreateRegistryBeansWhenRegistryEnabled() {
		this.contextRunner.withPropertyValues("spring.ai.alibaba.a2a.nacos.registry.enabled=true").run(context -> {
			assertThat(context).hasSingleBean(NacosAgentRegistry.class);
			assertThat(context).hasSingleBean(NacosA2aOperationService.class);
		});
	}

}
