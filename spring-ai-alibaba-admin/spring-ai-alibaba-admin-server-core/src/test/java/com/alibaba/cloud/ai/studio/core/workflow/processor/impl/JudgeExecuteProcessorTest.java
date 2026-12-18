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

package com.alibaba.cloud.ai.studio.core.workflow.processor.impl;

import com.alibaba.cloud.ai.studio.core.workflow.WorkflowContext;
import com.alibaba.cloud.ai.studio.core.workflow.WorkflowInnerService;
import com.alibaba.cloud.ai.studio.runtime.domain.workflow.Edge;
import com.alibaba.cloud.ai.studio.runtime.domain.workflow.Node;
import org.jgrapht.graph.DirectedAcyclicGraph;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class JudgeExecuteProcessorTest {

	static Stream<Arguments> scalarValues() {
		return Stream.of(Arguments.of("Number", null, false), Arguments.of("Number", "", false),
				Arguments.of("Number", 0, true), Arguments.of("Boolean", null, false),
				Arguments.of("Boolean", "", false), Arguments.of("Boolean", false, true),
				Arguments.of("String", "", false), Arguments.of("String", "value", true));
	}

	@ParameterizedTest
	@MethodSource("scalarValues")
	void routesMissingAndPresentValuesToOppositeBranches(String type, Object value, boolean present) {
		assertEquals(present ? "matched" : "default", branch(type, value, "isNotNull"));
		assertEquals(present ? "default" : "matched", branch(type, value, "isNull"));
	}

	private String branch(String type, Object value, String operator) {
		var context = new WorkflowContext();
		if (value != null) {
			context.getVariablesMap().put("amount", value);
		}
		var left = Map.of("type", type, "value_from", "refer", "value", "amount");
		var condition = Map.of("left", left, "right", Map.of(), "operator", operator);
		var matched = Map.of("id", "matched", "conditions", List.of(condition));
		var config = new Node.NodeCustomConfig();
		config.setNodeParam(Map.of("branches", List.of(matched, Map.of("id", "default"))));
		var node = new Node();
		node.setId("judge");
		node.setConfig(config);
		var graph = new DirectedAcyclicGraph<String, Edge>(Edge.class);
		graph.addVertex(node.getId());
		for (String target : List.of("matched", "default")) {
			graph.addVertex(target);
			var edge = new Edge();
			edge.setSource(node.getId());
			edge.setSourceHandle("judge_" + target);
			edge.setTarget(target);
			graph.addEdge(node.getId(), target, edge);
		}
		var processor = new JudgeExecuteProcessor(null, mock(WorkflowInnerService.class), null, null);
		return processor.innerExecute(graph, node, context).getMultiBranchResults().get(0).getConditionId();
	}

}
