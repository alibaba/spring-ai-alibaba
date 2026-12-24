---
title: "Pi integration"
description: "Run Pi with App Server and verify recovery using the original task ID."
---

# Pi integration

App Server loads Pi in the same Node.js process for coding and file tools. Configure your model and workspace locally, or choose [hosted Pi](../cloud/agents.md) for team releases and access control.

Build the source using the [quickstart](../quick-start.md). Run `export PATH="$PWD/bin:$PATH"` in the repository root or the unpacked distribution, then check that `agentrt --help` works.

## Prepare the environment

Stop any demo using the same port. Configure `OPENAI_BASE_URL`, `OPENAI_API_KEY` and `AGENTRT_MODEL` for the service process. `doctor` checks local dependencies and identity. On the first run you can start the service before logging in. Submit a real request to check model connectivity.

```bash
agentrt doctor --harness pi
agentrt server --harness pi --mode embedded --workspace ./project
```

Point `./project` to an existing directory you authorize. Pi runs in the service process with a Chat Completions model. The worker reconstructs context from committed messages, tool results and compaction summaries. Start a new session to load updated project instructions or skills. Extensions must manage their own private state.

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
