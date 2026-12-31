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

package com.alibaba.cloud.ai.studio.core.workflow.processor.impl;

import com.alibaba.cloud.ai.studio.core.workflow.WorkflowContext;
import com.alibaba.cloud.ai.studio.core.workflow.WorkflowInnerService;
import com.alibaba.cloud.ai.studio.core.workflow.runtime.WorkflowExecuteManager;
import com.alibaba.cloud.ai.studio.runtime.domain.workflow.Edge;
import com.alibaba.cloud.ai.studio.runtime.domain.workflow.Node;
import com.alibaba.cloud.ai.studio.runtime.domain.workflow.NodeStatusEnum;
import com.alibaba.cloud.ai.studio.runtime.domain.workflow.NodeTypeEnum;
import com.alibaba.cloud.ai.studio.runtime.enums.IteratorType;
import org.jgrapht.graph.DirectedAcyclicGraph;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class IteratorExecuteProcessorTest {

	static Stream<Arguments> scalarValues() {
		return Stream.of(Arguments.of("Number", null, false), Arguments.of("Number", "", false),
				Arguments.of("Number", 0, true), Arguments.of("Boolean", null, false),
				Arguments.of("Boolean", "", false), Arguments.of("Boolean", false, true),
				Arguments.of("String", "", false), Arguments.of("String", "value", true));
	}

	@ParameterizedTest
	@MethodSource("scalarValues")
	void evaluatesTerminationForMissingAndPresentValues(String type, Object value, boolean present)
			throws InterruptedException {
		assertEquals(present ? 0 : 1, executedIterations(type, value, "isNotNull"));
		assertEquals(present ? 1 : 0, executedIterations(type, value, "isNull"));
	}

	private int executedIterations(String type, Object value, String operator) throws InterruptedException {
		var context = new WorkflowContext();
		context.setTaskId("task-1");
		context.setRequestId("request-1");
		context.setStartTime(System.currentTimeMillis());
		context.setTaskStatus(NodeStatusEnum.EXECUTING.getCode());
		if (value != null) {
			context.getVariablesMap().put("amount", value);
		}
		var left = Map.of("type", type, "value_from", "refer", "value", "amount");
		var condition = Map.of("left", left, "right", Map.of(), "operator", operator);
		var termination = Map.of("id", "terminate", "conditions", List.of(condition));
		var block = Map.of("nodes", List.of(), "edges", List.of());
		var config = new Node.NodeCustomConfig();
		config.setOutputParams(List.of());
		config.setNodeParam(Map.of("iterator_type", IteratorType.ByCount.getCode(), "count_limit", 1, "terminations",
				List.of(termination), "block", block));
		var node = new Node();
		node.setId("iterator");
		node.setName("iterator");
		node.setType(NodeTypeEnum.ITERATOR.getCode());
		node.setConfig(config);
		var graph = new DirectedAcyclicGraph<String, Edge>(Edge.class);
		graph.addVertex(node.getId());
		var workflowExecuteManager = mock(WorkflowExecuteManager.class);
		var executions = new AtomicInteger();
		doAnswer(invocation -> {
			executions.incrementAndGet();
			WorkflowContext subContext = invocation.getArgument(1);
			subContext.setTaskStatus(NodeStatusEnum.SUCCESS.getCode());
			return null;
		}).when(workflowExecuteManager).syncExecute(any(), any());
		var processor = new IteratorExecuteProcessor(workflowExecuteManager, null, mock(WorkflowInnerService.class),
				null, null);
		processor.innerExecute(graph, node, context);
		return executions.get();
	}

}
