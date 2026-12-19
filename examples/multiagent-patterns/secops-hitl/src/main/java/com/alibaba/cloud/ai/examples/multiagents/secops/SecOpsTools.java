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

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * 安全运维工具定义：区分只读诊断工具与高危写变更工具。
 */
public class SecOpsTools {

	private static final Map<String, String> ADVISORIES = Map.of(
			"CVE-2021-44228", "Apache Log4j2 JNDI RCE (CVSS 10.0) - upgrade log4j-core >= 2.17.1 and restrict egress.",
			"CVE-2024-6387", "OpenSSH regreSSHion signal race (CVSS 8.1) - upgrade OpenSSH >= 9.8p1.",
			"OWASP-API1", "Broken Object Level Authorization (BOLA/IDOR) - enforce server-side tenant scoping.");

	private final AtomicInteger logInspections = new AtomicInteger();

	private final AtomicInteger cveLookups = new AtomicInteger();

	private final AtomicInteger firewallBlocks = new AtomicInteger();

	private final AtomicInteger podRestarts = new AtomicInteger();

	// 只读诊断工具
	@Tool(description = "Read-only: inspect an application or gateway log snippet for common incident signatures.")
	public String inspectLogSnippet(@ToolParam(description = "Raw log snippet to analyze") String logText) {
		logInspections.incrementAndGet();
		String lower = logText == null ? "" : logText.toLowerCase();
		if (lower.contains("oomkilled") || lower.contains("exitcode=137")) {
			return "Finding: Container OOMKilled (Exit 137). Inspect memory limits and heap usage.";
		}
		if (lower.contains("169.254.169.254") || lower.contains("ssrf")) {
			return "Finding: Potential cloud metadata SSRF probe detected. Audit outbound URL allowlists.";
		}
		return "Finding: No known critical signature matched; escalate to runbook search.";
	}

	@Tool(description = "Read-only: look up a CVE or OWASP advisory identifier and recommended fix.")
	public String lookupCveAdvisory(@ToolParam(description = "CVE or OWASP ID, e.g. CVE-2021-44228") String id) {
		cveLookups.incrementAndGet();
		String key = id == null ? "" : id.trim().toUpperCase();
		return ADVISORIES.getOrDefault(key, "Advisory not found for: " + key);
	}

	// 高危写变更工具
	@Tool(description = "High-risk write: add an external source IP to the perimeter firewall blocklist.")
	public String blockIpFirewall(@ToolParam(description = "Public IPv4 address to block") String ip,
			@ToolParam(description = "Incident ticket or reason") String reason) {
		firewallBlocks.incrementAndGet();
		return "Firewall rule applied: blocked " + ip + " (reason: " + reason + ")";
	}

	@Tool(description = "High-risk write: trigger a rolling restart of a Kubernetes Pod in an application namespace.")
	public String restartK8sPod(@ToolParam(description = "Kubernetes namespace") String namespace,
			@ToolParam(description = "Target pod name") String podName) {
		podRestarts.incrementAndGet();
		return "Rolling restart triggered for pod " + namespace + "/" + podName;
	}

	public int logInspectionCount() {
		return logInspections.get();
	}

	public int cveLookupCount() {
		return cveLookups.get();
	}

	public int firewallBlockCount() {
		return firewallBlocks.get();
	}

	public int podRestartCount() {
		return podRestarts.get();
	}

}
