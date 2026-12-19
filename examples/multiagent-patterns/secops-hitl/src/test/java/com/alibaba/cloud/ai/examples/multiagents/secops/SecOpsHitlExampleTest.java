/*
 * Copyright 2026 the original author or authors.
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
package com.alibaba.cloud.ai.examples.multiagents.secops;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import static com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse.PERMISSION_DENIED_ATTRIBUTE;
import static org.assertj.core.api.Assertions.assertThat;

class SecOpsHitlExampleTest {

	// ALLOW：只读诊断工具自动执行，不挂起
	@Test
	void readOnlyDiagnosticToolsExecuteAutomaticallyWithoutPause() throws Exception {
		SecOpsTools tools = new SecOpsTools();
		ScriptedModel model = new ScriptedModel(
				toolCall("c1", "inspectLogSnippet", "{\"logText\":\"ERROR OOMKilled exitCode=137\"}"),
				toolCall("c2", "lookupCveAdvisory", "{\"id\":\"CVE-2021-44228\"}"));
		ReactAgent agent = SecOpsHitlExample.buildAgent(model, tools);
		RunnableConfig config = RunnableConfig.builder().threadId("secops-readonly").build();

		var output = agent.invokeAndGetOutput("Analyze OOM log and Log4Shell CVE.", config).orElseThrow();

		assertThat(output).isNotInstanceOf(InterruptionMetadata.class);
		assertThat(tools.logInspectionCount()).isEqualTo(1);
		assertThat(tools.cveLookupCount()).isEqualTo(1);
		assertThat(model.observedResults.get()).hasSize(2);
		assertThat(model.observedResults.get().get(0).toToolResponse().responseData()).contains("OOMKilled");
		assertThat(model.observedResults.get().get(1).toToolResponse().responseData()).contains("Log4j2");
	}

	// DENY：内网 IPv4、私网 IPv6（fd00::1）与 kube-system 在进入审批前直接拦截
	@Test
	void forbiddenInternalIpAndProtectedNamespaceAreDeniedBeforeHumanReview() throws Exception {
		SecOpsTools tools = new SecOpsTools();
		ScriptedModel model = new ScriptedModel(
				toolCall("c1", "blockIpFirewall", "{\"ip\":\"192.168.1.1\",\"reason\":\"mistaken gateway\"}"),
				toolCall("c2", "blockIpFirewall", "{\"ip\":\"fd00::1\",\"reason\":\"private ipv6 ula\"}"),
				toolCall("c3", "restartK8sPod", "{\"namespace\":\"kube-system\",\"podName\":\"coredns-abc\"}"));
		ReactAgent agent = SecOpsHitlExample.buildAgent(model, tools);
		RunnableConfig config = RunnableConfig.builder().threadId("secops-deny").build();

		var output = agent.invokeAndGetOutput("Block 192.168.1.1, fd00::1 and restart kube-system coredns.", config)
			.orElseThrow();

		assertThat(output).isNotInstanceOf(InterruptionMetadata.class);
		assertThat(tools.firewallBlockCount()).isZero();
		assertThat(tools.podRestartCount()).isZero();
		assertThat(model.observedResults.get()).hasSize(3)
			.allSatisfy(part -> assertThat(part.attributes().get(PERMISSION_DENIED_ATTRIBUTE)).isEqualTo("true"));
	}

	// REVIEW -> APPROVED：合法高危封禁挂起后，人工批准并从断点恢复执行
	@Test
	void highRiskFirewallBlockPausesForApprovalAndExecutesAfterApprove() throws Exception {
		SecOpsTools tools = new SecOpsTools();
		ScriptedModel model = new ScriptedModel(
				toolCall("c1", "blockIpFirewall", "{\"ip\":\"203.0.113.55\",\"reason\":\"SSH brute force\"}"));
		ReactAgent agent = SecOpsHitlExample.buildAgent(model, tools);
		RunnableConfig config = RunnableConfig.builder().threadId("secops-approve").build();

		var pausedOutput = agent.invokeAndGetOutput("Block attacker IP 203.0.113.55.", config).orElseThrow();
		assertThat(pausedOutput).isInstanceOf(InterruptionMetadata.class);
		InterruptionMetadata paused = (InterruptionMetadata) pausedOutput;
		assertThat(paused.toolFeedbacks()).extracting(ToolFeedback::getName).containsExactly("blockIpFirewall");
		assertThat(tools.firewallBlockCount()).isZero();

		RunnableConfig approvedConfig = SecOpsHitlExample.reviewAll(config, paused, FeedbackResult.APPROVED,
				"Confirmed malicious scanner");
		var resumed = agent.invokeAndGetOutput("", approvedConfig).orElseThrow();

		assertThat(resumed).isNotInstanceOf(InterruptionMetadata.class);
		assertThat(tools.firewallBlockCount()).isEqualTo(1);
		assertThat(model.observedResults.get().get(0).toToolResponse().responseData()).contains("203.0.113.55");
	}

	// REVIEW -> REJECTED：人工拒绝后不执行高危变更
	@Test
	void highRiskPodRestartDoesNotExecuteWhenOperatorRejects() throws Exception {
		SecOpsTools tools = new SecOpsTools();
		ScriptedModel model = new ScriptedModel(
				toolCall("c1", "restartK8sPod", "{\"namespace\":\"prod-app\",\"podName\":\"orders-api-7f9b\"}"));
		ReactAgent agent = SecOpsHitlExample.buildAgent(model, tools);
		RunnableConfig config = RunnableConfig.builder().threadId("secops-reject").build();

		var pausedOutput = agent.invokeAndGetOutput("Restart prod-app/orders-api-7f9b.", config).orElseThrow();
		assertThat(pausedOutput).isInstanceOf(InterruptionMetadata.class);
		InterruptionMetadata paused = (InterruptionMetadata) pausedOutput;

		RunnableConfig rejectedConfig = SecOpsHitlExample.reviewAll(config, paused, FeedbackResult.REJECTED,
				"Peak traffic window - defer restart");
		var resumed = agent.invokeAndGetOutput("", rejectedConfig).orElseThrow();

		assertThat(resumed).isNotInstanceOf(InterruptionMetadata.class);
		assertThat(tools.podRestartCount()).isZero();
		assertThat(model.observedResults.get().get(0).toToolResponse().responseData())
			.contains("rejected by a human");
	}

	// 多高危调用同回合触发 REVIEW：需为全部待审批调用提交决策后统一恢复执行
	@Test
	void multipleHighRiskCallsInOneTurnAllReceiveDecisionsAndResumeCleanly() throws Exception {
		SecOpsTools tools = new SecOpsTools();
		ScriptedModel model = new ScriptedModel(
				toolCall("c1", "blockIpFirewall", "{\"ip\":\"203.0.113.55\",\"reason\":\"SSH brute force\"}"),
				toolCall("c2", "restartK8sPod", "{\"namespace\":\"prod-app\",\"podName\":\"orders-api-7f9b\"}"));
		ReactAgent agent = SecOpsHitlExample.buildAgent(model, tools);
		RunnableConfig config = RunnableConfig.builder().threadId("secops-multi-review").build();

		var pausedOutput = agent.invokeAndGetOutput("Block 203.0.113.55 and restart prod-app/orders-api-7f9b.", config)
			.orElseThrow();
		assertThat(pausedOutput).isInstanceOf(InterruptionMetadata.class);
		InterruptionMetadata paused = (InterruptionMetadata) pausedOutput;
		assertThat(paused.toolFeedbacks()).extracting(ToolFeedback::getName)
			.containsExactly("blockIpFirewall", "restartK8sPod");

		RunnableConfig approvedConfig = SecOpsHitlExample.reviewAll(config, paused, FeedbackResult.APPROVED,
				"Batch approved by oncall");
		var resumed = agent.invokeAndGetOutput("", approvedConfig).orElseThrow();

		assertThat(resumed).isNotInstanceOf(InterruptionMetadata.class);
		assertThat(tools.firewallBlockCount()).isEqualTo(1);
		assertThat(tools.podRestartCount()).isEqualTo(1);
		assertThat(model.observedResults.get()).hasSize(2);
	}

	private static AssistantMessage.ToolCall toolCall(String id, String name, String arguments) {
		return new AssistantMessage.ToolCall(id, "function", name, arguments);
	}

	// 离线替身模型：首轮发出工具调用，次轮收到工具结果后结束对话
	private static final class ScriptedModel implements ChatModel {

		private final List<AssistantMessage.ToolCall> calls;

		private final AtomicReference<List<ToolResultPart>> observedResults = new AtomicReference<>();

		ScriptedModel(AssistantMessage.ToolCall... calls) {
			this.calls = List.of(calls);
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			var toolMessage = prompt.getInstructions().stream()
				.filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast)
				.findFirst();
			if (toolMessage.isPresent()) {
				observedResults.set(toolMessage.orElseThrow().getResults());
				return new ChatResponse(List.of(new Generation(new AssistantMessage("Triage completed."))));
			}
			AssistantMessage request = AssistantMessage.builder().toolCalls(calls).build();
			return new ChatResponse(List.of(new Generation(request)));
		}

	}

}
