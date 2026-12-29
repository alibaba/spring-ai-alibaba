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

package com.alibaba.cloud.ai.studio.core.base.service.impl;

import com.alibaba.cloud.ai.studio.core.base.entity.McpServerEntity;
import com.alibaba.cloud.ai.studio.core.base.manager.MCPManager;
import com.alibaba.cloud.ai.studio.core.base.manager.RedisManager;
import com.alibaba.cloud.ai.studio.runtime.domain.RequestContext;
import com.alibaba.cloud.ai.studio.runtime.domain.mcp.McpServerDetail;
import com.alibaba.cloud.ai.studio.runtime.enums.McpServerStatusEnum;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpServerServiceImplToolDiscoveryTest {

	private static McpServerEntity serverEntity(String code) {
		McpServerEntity entity = new McpServerEntity();
		entity.setServerCode(code);
		entity.setStatus(McpServerStatusEnum.Normal.getCode());
		entity.setInstallType("SSE");
		entity.setHost("http://localhost:8080");
		entity.setDeployConfig("{}");
		return entity;
	}

	private static McpServerDetail serverDetail(String code) {
		McpServerDetail detail = new McpServerDetail();
		detail.setServerCode(code);
		return detail;
	}

	@Test
	void populateToolsConcurrentlyAvoidsSelfDeadlockOnBoundedSharedExecutor() {
		// 2-thread executor shared by BOTH McpServerServiceImpl and MCPManager with 6 servers:
		// previously deadlocked immediately because outer workers blocked on nested tasks in the same pool.
		ExecutorService boundedPool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(16));
		RedisManager redisManager = mock(RedisManager.class);

		MCPManager manager = new MCPManager(redisManager, boundedPool, Duration.ofSeconds(3)) {
			@Override
			public McpSyncClient getMcpSyncClient(McpServerEntity entity, Duration timeout) {
				McpSyncClient client = mock(McpSyncClient.class);
				McpSchema.JsonSchema schema = new McpSchema.JsonSchema("object", Map.of(), List.of(), false);
				McpSchema.Tool tool = new McpSchema.Tool("tool-" + entity.getServerCode(), "desc", schema);
				when(client.listTools()).thenReturn(new McpSchema.ListToolsResult(List.of(tool), null));
				return client;
			}
		};

		McpServerServiceImpl service = new McpServerServiceImpl(manager, redisManager, boundedPool);
		List<McpServerEntity> entities = new ArrayList<>();
		List<McpServerDetail> details = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			String code = "srv-" + i;
			entities.add(serverEntity(code));
			details.add(serverDetail(code));
		}

		try {
			service.populateToolsConcurrently(entities, details, new RequestContext(), 3);
			for (McpServerDetail detail : details) {
				assertThat(detail.getTools()).hasSize(1);
				assertThat(detail.getTools().get(0).getName()).isEqualTo("tool-" + detail.getServerCode());
			}
		}
		finally {
			boundedPool.shutdownNow();
		}
	}

	@Test
	void populateToolsConcurrentlyClosesTimedOutClientExactlyOnceAndHandlesPoolRejection() throws Exception {
		// Capacity = 1 thread + 1 queue slot -> 3rd task triggers RejectedExecutionException
		ExecutorService tightPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(1));
		RedisManager redisManager = mock(RedisManager.class);
		CountDownLatch interrupted = new CountDownLatch(1);
		McpSyncClient slowClient = mock(McpSyncClient.class);
		doAnswer(inv -> {
			try {
				Thread.sleep(5_000);
			}
			catch (InterruptedException e) {
				interrupted.countDown();
				Thread.currentThread().interrupt();
				throw new RuntimeException(e);
			}
			return null;
		}).when(slowClient).initialize();

		MCPManager manager = new MCPManager(redisManager, tightPool, Duration.ofSeconds(1)) {
			@Override
			public McpSyncClient getMcpSyncClient(McpServerEntity entity, Duration timeout) {
				return slowClient;
			}
		};

		McpServerServiceImpl service = new McpServerServiceImpl(manager, redisManager, tightPool);
		List<McpServerEntity> entities = List.of(serverEntity("s1"), serverEntity("s2"), serverEntity("s3"));
		List<McpServerDetail> details = List.of(serverDetail("s1"), serverDetail("s2"), serverDetail("s3"));

		try {
			service.populateToolsConcurrently(entities, details, new RequestContext(), 1);
			assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
			// A cancelled task can still occupy the only queue slot. Wait for cleanup
			// without submitting another task to the saturated executor.
			tightPool.shutdown();
			assertThat(tightPool.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
			verify(slowClient, times(1)).close();
			for (McpServerDetail detail : details) {
				assertThat(detail.getTools()).isNotNull().isEmpty();
			}
		}
		finally {
			tightPool.shutdownNow();
		}
	}

}
