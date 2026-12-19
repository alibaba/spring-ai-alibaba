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

import java.net.InetAddress;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback.FeedbackResult;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.permission.ToolPermissionPolicy;
import com.alibaba.cloud.ai.graph.agent.permission.ToolPermissionPolicy.Decision;
import com.alibaba.cloud.ai.graph.agent.permission.ToolPermissionPolicy.Rule;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.support.ToolCallbacks;

/**
 * 安全运维 Agent 示例：演示声明式 {@link ToolPermissionPolicy} 权限分级与 HITL 人工审批断点恢复。
 */
public final class SecOpsHitlExample {

	private static final Logger logger = LoggerFactory.getLogger(SecOpsHitlExample.class);

	private static final ObjectMapper JSON = new ObjectMapper();

	private static final Set<String> PROTECTED_NAMESPACES = Set.of("kube-system", "kube-public", "kube-node-lease");

	private static final String SYSTEM_INSTRUCTION = """
			You are a SecOps incident triage assistant.
			Use read-only diagnostic tools first to inspect logs or look up CVEs.
			Only call high-risk remediation tools (blockIpFirewall, restartK8sPod) when explicitly requested.
			If a tool call is denied by policy or rejected by a human operator, explain the reason clearly.
			""";

	private SecOpsHitlExample() {
	}

	public static void main(String[] args) throws Exception {
		String apiKey = requiredEnv("DASHSCOPE_API_KEY");
		String modelName = System.getenv().getOrDefault("SECOPS_MODEL", "qwen-plus");

		ChatModel chatModel = DashScopeChatModel.builder()
			.dashScopeApi(DashScopeApi.builder().apiKey(apiKey).build())
			.defaultOptions(DashScopeChatOptions.builder().model(modelName).temperature(0.1).build())
			.build();

		SecOpsTools tools = new SecOpsTools();
		ReactAgent agent = buildAgent(chatModel, tools);

		RunnableConfig config = RunnableConfig.builder().threadId("secops-" + UUID.randomUUID()).build();
		var firstOutput = agent
			.invokeAndGetOutput("Block malicious scanner IP 203.0.113.55 for brute-force SSH attempts.", config)
			.orElseThrow();

		// 命中 REVIEW 挂起后，注入人工批准结果并从原 threadId 断点恢复
		if (firstOutput instanceof InterruptionMetadata paused) {
			logger.info("HITL paused for approval: {}", paused.toolFeedbacks());
			RunnableConfig approvedConfig = reviewFirst(config, paused, FeedbackResult.APPROVED, null,
					"Verified in SIEM alerts");
			var resumed = agent.invokeAndGetOutput("", approvedConfig).orElseThrow();
			logger.info("Resumed after approval: {}", resumed);
		}
		else {
			logger.info("Completed without pause: {}", firstOutput);
		}
	}

	/**
	 * 声明式工具权限策略（默认拒绝，自上而下首条命中）：非法目标的 DENY 必须排在 REVIEW 之前。
	 */
	public static ToolPermissionPolicy buildPolicy() {
		return ToolPermissionPolicy.ordered(Decision.DENY,
				// 只读工具直接放行
				Rule.tool("inspectLogSnippet", Decision.ALLOW),
				Rule.tool("lookupCveAdvisory", Decision.ALLOW),
				// 内网/回环 IP 与系统命名空间前置拒绝，其余高危写操作挂起审批
				Rule.when(req -> "blockIpFirewall".equals(req.getToolName()) && isInternalIpArgument(req.getArguments()),
						Decision.DENY),
				Rule.tool("blockIpFirewall", Decision.REVIEW),
				Rule.when(req -> "restartK8sPod".equals(req.getToolName())
						&& isProtectedNamespaceArgument(req.getArguments()), Decision.DENY),
				Rule.tool("restartK8sPod", Decision.REVIEW));
	}

	/**
	 * 组装挂载权限策略与 {@link MemorySaver} Checkpoint 的 {@link ReactAgent}。
	 */
	public static ReactAgent buildAgent(ChatModel chatModel, SecOpsTools tools) {
		return ReactAgent.builder()
			.name("secops-hitl-agent")
			.instruction(SYSTEM_INSTRUCTION)
			.model(chatModel)
			.tools(ToolCallbacks.from(tools))
			.toolPermissionPolicy(buildPolicy())
			.saver(new MemorySaver())
			.build();
	}

	/**
	 * 封装人工审批决策并挂载回原线程的 {@link RunnableConfig}。
	 */
	public static RunnableConfig reviewFirst(RunnableConfig config, InterruptionMetadata paused,
			FeedbackResult decision, String editedArguments, String comment) {
		ToolFeedback pending = paused.toolFeedbacks().get(0);
		ToolFeedback.Builder feedback = ToolFeedback.builder(pending).result(decision);
		if (editedArguments != null) {
			feedback.arguments(editedArguments);
		}
		if (comment != null) {
			feedback.description(comment);
		}
		InterruptionMetadata resumeMeta = InterruptionMetadata.builder(paused)
			.toolFeedbacks(List.of(feedback.build()))
			.build();
		return RunnableConfig.builder(config).addHumanFeedback(resumeMeta).build();
	}

	// 拦截私网、回环与链路本地 IP（解析异常按 Fail-Closed 拒绝）
	static boolean isInternalIpArgument(String argumentsJson) {
		String ip = extractJsonField(argumentsJson, "ip");
		if (ip == null || ip.isBlank()) {
			return true;
		}
		try {
			InetAddress addr = InetAddress.getByName(ip.trim());
			return addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
					|| addr.isSiteLocalAddress() || addr.isMulticastAddress();
		}
		catch (Exception ex) {
			return true;
		}
	}

	// 拦截受保护的 K8s 系统命名空间
	static boolean isProtectedNamespaceArgument(String argumentsJson) {
		String ns = extractJsonField(argumentsJson, "namespace");
		if (ns == null || ns.isBlank()) {
			return true;
		}
		return PROTECTED_NAMESPACES.contains(ns.trim().toLowerCase());
	}

	private static String extractJsonField(String json, String fieldName) {
		if (json == null || json.isBlank()) {
			return null;
		}
		try {
			JsonNode node = JSON.readTree(json);
			JsonNode value = node.get(fieldName);
			return value != null && value.isTextual() ? value.asText() : null;
		}
		catch (Exception ex) {
			return null;
		}
	}

	private static String requiredEnv(String name) {
		String value = System.getenv(name);
		if (value == null || value.isBlank()) {
			throw new IllegalStateException("Missing required environment variable: " + name);
		}
		return value;
	}

}
