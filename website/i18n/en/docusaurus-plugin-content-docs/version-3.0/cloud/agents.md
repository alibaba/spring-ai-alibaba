---
title: "Agent definitions and versions"
description: "Understand how agent versions, environments and model routes affect new and existing sessions."
---

# Agent definitions and versions

Publishers choose instructions, a model, tools and a default environment. The platform pins the Pi version in the agent definition. A published version lets multiple users share a configuration and keeps long-running tasks associated with compatible execution settings.

## Inspect the selected definition

```bash
agentrt agents
agentrt environments
agentrt --agent "$AGENT_ID" agent show
agentrt --agent "$AGENT_ID" versions
agentrt --agent "$AGENT_ID" agent tools
agentrt new "Pinned session" --agent "$AGENT_ID" --version "$VERSION" --environment "$ENV_ID"
```

Without an explicit agent, the CLI checks `AGENTRT_AGENT`, then the personal default or only available candidate. Pass `--agent` when choices are ambiguous. The environment determines where tools run. The workspace revision determines available files, skills and MCP configuration.

## Update and publish

Edit the agent in the console or place the current `version` and changed fields in JSON and run `agentrt agent update changes.json` for the selected agent. On conflict, reload and merge. File and tool changes also require [publishing and adopting a workspace](workspace.md).

Existing sessions retain their original versions. Open a new session to see changes. Pending decisions still refer to the original tool definitions. Current permissions continue to apply even with a pinned version.

## Managed Pi

Cloud Agents pins Pi 1.10.0 for new definitions. Choose your model, instructions, tools and environment. The platform sets and validates the engine version. Omit `harness` when editing a definition. Incompatible engine selections are rejected. Republish older definitions on the managed version and create a new session. Keep a compatible deployment available while completing existing work.

To run your own [Spring AI, AgentScope or Codex application](../runtime/harnesses.md), connect it to a standalone Runtime. To move compatible Pi model steps for a personal session, review [execution placement](devices.md).
