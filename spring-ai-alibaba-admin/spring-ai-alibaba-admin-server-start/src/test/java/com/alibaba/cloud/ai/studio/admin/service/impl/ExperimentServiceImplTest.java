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
package com.alibaba.cloud.ai.studio.admin.service.impl;

import com.alibaba.cloud.ai.studio.admin.dto.ChatSession;
import com.alibaba.cloud.ai.studio.admin.dto.EvaluatorDebugResult;
import com.alibaba.cloud.ai.studio.admin.dto.PromptVersionDetail;
import com.alibaba.cloud.ai.studio.admin.entity.DatasetItemDO;
import com.alibaba.cloud.ai.studio.admin.entity.DatasetVersionDO;
import com.alibaba.cloud.ai.studio.admin.entity.EvaluatorVersionDO;
import com.alibaba.cloud.ai.studio.admin.entity.ExperimentDO;
import com.alibaba.cloud.ai.studio.admin.mapper.DatasetItemMapper;
import com.alibaba.cloud.ai.studio.admin.mapper.DatasetVersionMapper;
import com.alibaba.cloud.ai.studio.admin.mapper.EvaluatorMapper;
import com.alibaba.cloud.ai.studio.admin.mapper.EvaluatorVersionMapper;
import com.alibaba.cloud.ai.studio.admin.mapper.ExperimentMapper;
import com.alibaba.cloud.ai.studio.admin.mapper.ExperimentResultMapper;
import com.alibaba.cloud.ai.studio.admin.service.ChatSessionService;
import com.alibaba.cloud.ai.studio.admin.service.PromptVersionService;
import com.alibaba.cloud.ai.studio.admin.utils.ModelConfigParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExperimentServiceImplTest {

	private final ExperimentMapper experimentMapper = mock(ExperimentMapper.class);

	private final ExperimentResultMapper resultMapper = mock(ExperimentResultMapper.class);

	private final DatasetVersionMapper datasetVersionMapper = mock(DatasetVersionMapper.class);

	private final EvaluatorVersionMapper evaluatorVersionMapper = mock(EvaluatorVersionMapper.class);

	private final DatasetItemMapper datasetItemMapper = mock(DatasetItemMapper.class);

	private final ModelConfigParser modelConfigParser = mock(ModelConfigParser.class);

	private final PromptVersionService promptVersionService = mock(PromptVersionService.class);

	private final ChatSessionService chatSessionService = mock(ChatSessionService.class);

	private final EvaluatorServiceImpl evaluatorService = mock(EvaluatorServiceImpl.class);

	private final ChatClient chatClient = mock(ChatClient.class, RETURNS_DEEP_STUBS);

	private ExperimentServiceImpl service;

	@BeforeEach
	void setUp() throws Exception {
		service = new ExperimentServiceImpl(experimentMapper, resultMapper, datasetVersionMapper,
				mock(EvaluatorMapper.class), evaluatorVersionMapper, datasetItemMapper, modelConfigParser);
		ReflectionTestUtils.setField(service, "promptVersionService", promptVersionService);
		ReflectionTestUtils.setField(service, "chatSessionService", chatSessionService);
		ReflectionTestUtils.setField(service, "evaluatorServiceImpl", evaluatorService);

		when(experimentMapper.selectById(1L)).thenReturn(ExperimentDO.builder()
			.id(1L)
			.status("RUNNING")
			.datasetVersionId(2L)
			.evaluationObjectConfig("""
					{"type": "prompt", "config": {"promptKey": "faq", "version": "1", "variableMap": []}}""")
			.evaluatorConfig("""
					[{"evaluatorVersionId": 3, "variableMap": []}]""")
			.build());
		when(datasetVersionMapper.selectById(2L))
			.thenReturn(DatasetVersionDO.builder().datasetId(4L).datasetItems("[5, 6]").build());
		DatasetItemDO item = DatasetItemDO.builder().id(5L).dataContent("{\"input\": \"question\"}").build();
		when(datasetItemMapper.selectByDatasetIdAndItemIds(4L, List.of(5L, 6L))).thenReturn(List.of(item, item));
		when(promptVersionService.getByPromptKeyAndVersion("faq", "1"))
			.thenReturn(PromptVersionDetail.builder().promptKey("faq").version("1").variables("{}").build());
		when(modelConfigParser.replaceVariables(any(), any())).thenReturn("prompt");
		when(chatSessionService.createSession(any(), any(), any(), any(), any()))
			.thenReturn(mock(ChatSession.class));
		when(chatSessionService.getOrCreateSessionChatClient(any(), any())).thenReturn(chatClient);
		when(chatClient.prompt(anyString()).messages(anyList()).call().content()).thenReturn("answer");
		when(evaluatorVersionMapper.selectById(3L)).thenReturn(EvaluatorVersionDO.builder().variables("{}").build());
	}

	@Test
	void experimentFailsWhenEveryModelCallFails() {
		when(chatClient.prompt(anyString()).messages(anyList()).call().content())
			.thenThrow(new IllegalStateException("401 invalid API key"));

		assertEquals("FAILED", runToFinalStatus());
		verify(resultMapper, never()).batchInsert(any());
	}

	@Test
	void experimentFailsWhenNoScoreIsANumber() {
		when(evaluatorService.evaluatorTest(any())).thenReturn(score("8/10"));

		assertEquals("FAILED", runToFinalStatus());
		verify(evaluatorService, times(2)).evaluatorTest(any());
		verify(resultMapper, never()).batchInsert(any());
	}

	@Test
	void experimentCompletesWhenOneItemIsScored() {
		when(evaluatorService.evaluatorTest(any())).thenReturn(score("8/10"), score("0"));

		assertEquals("COMPLETED", runToFinalStatus());
		verify(resultMapper).batchInsert(any());
	}

	private String runToFinalStatus() {
		service.restartById(1L);
		AtomicReference<String> status = new AtomicReference<>();
		verify(experimentMapper, timeout(10_000)).updateById(argThat(change -> {
			status.set(change.getStatus());
			return change.getStatus() != null;
		}));
		return status.get();
	}

	private static EvaluatorDebugResult score(String score) {
		EvaluatorDebugResult result = new EvaluatorDebugResult();
		result.setScore(score);
		return result;
	}

}
