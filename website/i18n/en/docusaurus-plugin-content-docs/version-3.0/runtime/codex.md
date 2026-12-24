---
title: "Codex integration"
description: "Run Codex with App Server and verify recovery using the original task ID."
---

# Codex integration

App Server starts a local worker. The worker communicates with native Codex over standard input and output. Clients use the App Server session endpoint.

Build the source using the [quickstart](../quick-start.md). Run `export PATH="$PWD/bin:$PATH"` in the repository root or the unpacked distribution, then check that `agentrt --help` works.

## Prepare the environment

Stop any demo using the same port. Configure `OPENAI_BASE_URL`, `OPENAI_API_KEY` and `AGENTRT_MODEL` for the service process. `doctor` checks local dependencies and identity. On the first run you can start the service before logging in. Submit a real request to check model connectivity.

```bash
agentrt doctor --harness codex
agentrt server --harness codex --mode subprocess --workspace ./project
```

Install a Codex CLI that supports dynamic tools and use a Responses API endpoint. Set `AGENTRT_CODEX_BIN` to select the executable. The worker launches `codex app-server`.

On takeover, the worker uses `thread/resume` to reopen the native thread saved by this integration. Call IDs distinguish parallel calls even when the tool name and arguments match. Keep a compatible CLI version available. Sessions started independently in another terminal are outside this recovery path.

## Submit and retrieve a task

In a second terminal, run `export PATH="$PWD/bin:$PATH"` in the same directory. [Log in locally](../sdk/cli.md) and submit a request.

```bash
agentrt --agent default new "Project review"
agentrt --agent default send "List the top-level files" --request files-1
agentrt --agent default receipt files-1
agentrt --agent default status
```

After restarting, use the same data directory, workspace and harness. Retrieve the original Turn with the session ID and `receipt files-1`. Respond to any outstanding approval in that session. In production your deployment system can start [external workers](deployment.md).

To send only selected work from your current assistant, use [task delegation](pi-codex.md).
