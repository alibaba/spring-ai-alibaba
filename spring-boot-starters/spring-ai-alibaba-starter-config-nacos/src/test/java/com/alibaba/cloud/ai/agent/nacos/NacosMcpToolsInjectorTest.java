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
package com.alibaba.cloud.ai.agent.nacos;

import java.util.List;

import com.alibaba.cloud.ai.agent.nacos.tools.NacosMcpGatewayToolsInitializer;
import com.alibaba.cloud.ai.agent.nacos.vo.McpServersVO;
import com.alibaba.cloud.ai.mcp.nacos.service.NacosMcpOperationService;
import org.junit.jupiter.api.Test;

import org.springframework.ai.tool.ToolCallback;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class NacosMcpToolsInjectorTest {

	@Test
	void convertReturnsEmptyListWhenMcpServersVoIsNull() {
		List<ToolCallback> tools = NacosMcpToolsInjector.convert(mock(NacosOptions.class), null);
		assertTrue(tools.isEmpty());
	}

	@Test
	void convertReturnsEmptyListWhenMcpServersListIsNull() {
		List<ToolCallback> tools = NacosMcpToolsInjector.convert(mock(NacosOptions.class), new McpServersVO());
		assertTrue(tools.isEmpty());
	}

	@Test
	void initializerReturnsEmptyListWhenMcpServersIsNull() {
		NacosMcpGatewayToolsInitializer initializer = new NacosMcpGatewayToolsInitializer(
				mock(NacosMcpOperationService.class), null);
		List<ToolCallback> tools = initializer.initializeTools();
		assertTrue(tools.isEmpty());
	}

}
