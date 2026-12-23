/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.examples.durable;

import com.alibaba.cloud.ai.agent.durable.DurableAgent;
import com.alibaba.cloud.ai.agent.durable.DurableGateway;
import com.alibaba.cloud.ai.agent.durable.DurableHttpGateway;
import com.alibaba.cloud.ai.agent.durable.DurableTask;
import com.alibaba.cloud.ai.agent.durable.DurableWakeup;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;
import tools.jackson.databind.node.StringNode;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

/** The parent runs unchanged against the embedded host or in a separate JVM over HTTP. */
public final class OrderGraph {

	private final DurableAgent refund;
	private final CompiledGraph graph;
	private final RunnableConfig parent = RunnableConfig.builder().threadId("order-42").build();

	public OrderGraph(DurableGateway gateway, Path checkpoints) throws Exception {
		this.refund = DurableAgent.builder().name("refund").gateway(gateway).namespace("orders")
				.definition("refund-flow").invocationKey("refundId").outputKey("refundResult").build();
		var saver = FileSystemSaver.builder().targetFolder(checkpoints).build();
		this.graph = new StateGraph().addNode("refund", refund.asNode())
				.addEdge(StateGraph.START, "refund").addEdge("refund", StateGraph.END)
				.compile(CompileConfig.builder().taskCheckpoints(true)
						.saverConfig(SaverConfig.builder().register(saver).build()).build());
	}

	public DurableTask submit() {
		graph.invokeAndGetOutput(Map.of("input", "order-42", "refundId", "refund-42"), parent);
		return refund.task(graph.getState(parent).state()).orElseThrow();
	}

	public String completed() {
		var output = new DurableWakeup(graph, refund).check(parent).orElseThrow();
		return output.state().<String>value("refundResult").orElseThrow();
	}

	public static void main(String[] args) throws Exception {
		var http = new DurableHttpGateway(URI.create(args[0]));
		var order = new OrderGraph(http, Path.of(args[1]));
		if (args.length > 2 && args[2].equals("resume")) {
			var task = order.refund.task(order.graph.getState(order.parent).state()).orElseThrow();
			order.await(task);
			return;
		}
		var task = order.submit();
		for (int i = 0; i < 100; i++) {
			var current = order.refund.refresh(task);
			if (current.status() == DurableTask.Status.WAITING) {
				task.signal(http, "bank-42", "x.graph.bank", StringNode.valueOf("paid"));
				break;
			}
			Thread.sleep(50);
		}
		if (args.length == 2) {
			order.await(task);
		}
	}

	private void await(DurableTask task) throws InterruptedException {
		for (int i = 0; i < 100; i++) {
			if (refund.refresh(task).status().terminal()) {
				System.out.println(completed());
				return;
			}
			Thread.sleep(50);
		}
		throw new IllegalStateException("Check the saved Turn " + task.turnId());
	}
}
