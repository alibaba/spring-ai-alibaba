# SecOps Incident Triage with Declarative Tool Permissions & HITL Approval

This example demonstrates enterprise governance for a Security Operations (SecOps) `ReactAgent` using Spring AI Alibaba's `ToolPermissionPolicy`, `HumanInTheLoopHook` (`InterruptionMetadata`), and `MemorySaver` checkpointing.

## Architecture

```mermaid
flowchart LR
  U[Security Alert / Operator Prompt] --> A[ReactAgent + ToolPermissionPolicy]
  A -->|ALLOW: read-only| RO[inspectLogSnippet / lookupCveAdvisory]
  A -->|DENY: internal IP or kube-system| BLOCK[Immediate Policy Denial]
  A -->|REVIEW: external IP or app Pod| PAUSE[Pause via InterruptionMetadata + MemorySaver]
  PAUSE -->|Operator APPROVED| EXEC[blockIpFirewall / restartK8sPod]
  PAUSE -->|Operator REJECTED| SAFE[Abort Write & Summarize]
```

## What It Demonstrates

1. **Default-Deny Declarative Policy (`ToolPermissionPolicy.ordered`)**:
   - Read-only diagnostics (`inspectLogSnippet`, `lookupCveAdvisory`) execute automatically (`Decision.ALLOW`).
   - Unsafe targets (RFC1918/loopback/link-local IPs or `kube-system` / `kube-public` / `kube-node-lease` namespaces) are denied immediately (`Decision.DENY`) before alerting human operators.
   - Legitimate high-risk remediations (`blockIpFirewall`, `restartK8sPod`) require human confirmation (`Decision.REVIEW`).
2. **Checkpointed Pause & Resume**:
   - High-risk tool invocations suspend cleanly into `MemorySaver` and return `InterruptionMetadata`.
   - Operators resume the exact thread with `FeedbackResult.APPROVED` or `FeedbackResult.REJECTED` via `RunnableConfig.builder(config).addHumanFeedback(...)`.
3. **Deterministic Offline Verification**:
   - `SecOpsHitlExampleTest` verifies all four governance paths (`ALLOW`, `DENY`, `REVIEW -> APPROVED`, `REVIEW -> REJECTED`) without requiring live LLM credentials.

## Run Offline Tests (No API Key Required)

```bash
cd examples/multiagent-patterns/secops-hitl
../../../mvnw test
```

## Run Against DashScope (Live LLM)

```bash
export DASHSCOPE_API_KEY=your-api-key
cd examples/multiagent-patterns/secops-hitl
../../../mvnw compile exec:java
```
