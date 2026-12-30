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

import com.alibaba.cloud.ai.studio.admin.common.PageResult;
import com.alibaba.cloud.ai.studio.admin.dto.request.EvaluatorListRequest;
import com.alibaba.cloud.ai.studio.admin.dto.request.EvaluatorVersionListRequest;
import com.alibaba.cloud.ai.studio.admin.entity.EvaluatorDO;
import com.alibaba.cloud.ai.studio.admin.entity.EvaluatorVersionDO;
import com.alibaba.cloud.ai.studio.admin.mapper.EvaluatorMapper;
import com.alibaba.cloud.ai.studio.admin.mapper.EvaluatorVersionMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EvaluatorPagingTest {

	private final EvaluatorMapper evaluatorMapper = mock(EvaluatorMapper.class);

	private final EvaluatorVersionMapper versionMapper = mock(EvaluatorVersionMapper.class);

	@Test
	void evaluatorListReportsTheTotalAndTheCurrentPage() {
		when(evaluatorMapper.selectList(null, 10, 10)).thenReturn(List.of(EvaluatorDO.builder().build()));
		when(evaluatorMapper.count(null)).thenReturn(23);
		EvaluatorListRequest request = new EvaluatorListRequest();
		request.setPageNumber(2);

		assertSecondOfThreePages(new EvaluatorServiceImpl(evaluatorMapper, versionMapper, null, null).list(request));
	}

	@Test
	void versionListReportsTheTotalAndTheCurrentPage() {
		when(versionMapper.selectListByEvaluatorId(7L, null, 10, 10))
			.thenReturn(List.of(EvaluatorVersionDO.builder().build()));
		when(versionMapper.countByEvaluatorId(7L, null)).thenReturn(23);
		EvaluatorVersionListRequest request = new EvaluatorVersionListRequest();
		request.setEvaluatorId(7L);
		request.setPageNumber(2);

		assertSecondOfThreePages(new EvaluatorVersionServiceImpl(versionMapper).list(request));
	}

	private void assertSecondOfThreePages(PageResult<?> page) {
		assertEquals(23, page.getTotalCount());
		assertEquals(3, page.getTotalPage());
		assertEquals(2, page.getPageNumber());
		assertEquals(10, page.getPageSize());
		assertEquals(1, page.getPageItems().size());
	}

}
