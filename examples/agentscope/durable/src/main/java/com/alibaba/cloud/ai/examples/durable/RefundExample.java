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

import com.alibaba.cloud.ai.agent.durable.EmbeddedDurable;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import tools.jackson.databind.node.StringNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** No network credentials required. A signal simulates the bank's callback. */
public final class RefundExample {

	static DurableRuntime host(Path database) {
		return host(database, new Bank());
	}

	private static DurableRuntime host(Path database, HarnessAdapter bank) {
		return DurableRuntime.builder().backend(new TransactionalSessionBackend(JdbcRecordStore.sqlite(database)))
				.harness("refund-flow", "v1", bank).build();
	}

	private static final class Bank implements HarnessAdapter {

		@Override
		public Capabilities capabilities() {
			return new Capabilities("1", RecoveryBoundary.CHECKPOINT, EventDelivery.COMPLETED, false, List.of("text"));
		}

		@Override
		public void execute(HarnessContext context) {
			var frame = context.initialFrame();
			var order = frame.input().at("/content/0/text").asText();
			boolean paid = frame.signals().stream().anyMatch(signal -> "x.graph.bank".equals(signal.key())
					&& "paid".equals(signal.value().asText()));
			context.commit(new Commit("commit-" + frame.turn().revision(), frame.turn().revision(),
					DurableJson.value(Map.of("order", order)), List.of(), List.of(),
					frame.signals().stream().map(Signal::id).toList(), List.of(),
					paid ? TurnStatus.SUCCEEDED : TurnStatus.WAITING,
					paid ? null : new WaitCondition("x.graph.bank", 0),
					paid ? DurableJson.value("paid " + order) : null, null));
		}
	}

	public static void main(String[] args) throws Exception {
		System.out.println(refund(Files.createTempDirectory("durable-orders-")));
	}

	static String refund(Path directory) throws Exception {
		return refund(directory, new Bank());
	}

	static String refund(Path directory, HarnessAdapter bank) throws Exception {
		try (var runtime = host(directory.resolve("refund.db"), bank)) {
			var gateway = new EmbeddedDurable(runtime);
			var order = new OrderGraph(gateway, directory.resolve("parent"));
			var task = order.submit();
			var thread = new ThreadKey(new SessionKey(task.namespace(), task.sessionId()), task.threadId());
			runtime.tick(thread);
			task.signal(gateway, "bank-42", "x.graph.bank", StringNode.valueOf("paid"));
			runtime.tick(thread);
			return order.completed();
		}
	}
}
