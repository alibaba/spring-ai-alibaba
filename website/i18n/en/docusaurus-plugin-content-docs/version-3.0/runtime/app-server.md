---
title: "Local App Server"
description: "Configure a model, a workspace, worker isolation and local storage."
---

# Local App Server

App Server exposes the session API, event streams and Web Chat on your machine. It uses SQLite by default. TypeScript and Pi can run inside the Node.js process. [Build the source](../quick-start.md) first and run the following commands from the repository root.

![App Server, embedded execution and separate processes](/img/docs-3.0/app-server.svg)

Use an embedded Worker to exercise the full path on one machine. Moving execution to an external Worker keeps the client session endpoint in place. Workers connect with separate credentials. See the [protocol reference](protocol.md).

## Server data and client settings

| Process | Default directory | Override | Contents |
| --- | --- | --- | --- |
| App Server | `.agentrt/` under the working directory | `AGENTRT_APP_HOME` | Local SQLite database `runtime.db` and credentials in `local.env` |
| CLI and ACP | `~/.agentrt/` | `AGENTRT_HOME` | Endpoint, sign-in details and current session selection |

Restart App Server with the same data directory. Set `AGENTRT_APP_HOME` to an absolute path if you start the same server from different projects. On another device, sign in to the same service with your own account. The database stays on the server.

## Connect a model

The `serve` command uses a fixture. For an OpenAI Chat Completions compatible provider, set `OPENAI_API_KEY` in the server environment, then use `server`. Replace the endpoint and model with your provider's values.

```bash
export AGENTRT_APP_HOME="$HOME/.agentrt-project"
export OPENAI_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
export AGENTRT_MODEL=qwen4-max
agentrt server --harness typescript --mode embedded
```

Stop the demo if it occupies the same port. Alternatively set `AGENTRT_LOCAL_PORT` and update the client URL. When switching data directories, sign in again with the user token from the new directory's `local.env`.

## Bind a project directory

```bash
agentrt server --harness pi --workspace /path/to/project
```

Keep service data outside the workspace. The built-in TypeScript, Pi and Codex agents can read and search files after binding a directory. Each `write` and `edit` needs approval. Enabling `--allow-shell` also permits commands with the service account's host permissions, potentially beyond that directory. Isolate untrusted projects.

## Choose a worker mode

| `server --mode` | Location | Requirements |
| --- | --- | --- |
| `embedded` | In the server process | TypeScript or Pi for local development |
| `subprocess` | Locally supervised process | Install dependencies for a Codex, Java or Node.js worker |
| `remote` | Separate process or machine | Start a compatible worker with its own credentials |

Set `AGENTRT_WORKERS` to declare multiple pools. This overrides single-harness options. The default agent uses the first pool. Here the service runs two worker modes.

```bash
export AGENTRT_WORKERS='[{"harness":"typescript","mode":"embedded","concurrency":4},{"harness":"pi","mode":"subprocess"}]'
agentrt server
```

Worker mode is independent of the [client connection mode](../sdk/overview.md). An external worker needs access to the original workspace path and must understand the existing session's state format.

When a [Spring AI or AgentScope application](java-starters.md) hosts the Worker, the Java launcher selects `remote`. App Server provides local APIs and storage without starting a second JVM.

## Client connection and worker selection

`agentrt connect local` selects the service that holds your sessions. `agentrt server --harness pi` selects how the service runs agents. A single harness can serve multiple business agents. To send selected tasks from an existing assistant, use [task delegation](pi-codex.md).
