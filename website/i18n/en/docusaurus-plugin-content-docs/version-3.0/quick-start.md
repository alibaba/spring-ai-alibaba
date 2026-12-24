---
title: "Quickstart"
description: "Start a local task with a fixture model, restart the server and approve the same Turn in a browser."
---

# Quickstart

Use two terminals and a browser to test recovery. The demo uses a fixture model and tool. You need Node.js 22.19+, pnpm 11.22 and Git. No model key, Java installation or Docker daemon is required.

> This guide covers the 3.0 development line. Native Java samples, CLI delegation and device inference depend on the source revision. Check the prerequisites in each guide.

## 1. Start App Server

The 3.0 guides target the [standalone source branch](https://github.com/alibaba/spring-ai-alibaba/tree/feat/durable-runtime-standalone). If you already have a checkout, start with dependency installation. Commands use Bash or Zsh.

```bash
git clone --single-branch --branch feat/durable-runtime-standalone \
  https://github.com/alibaba/spring-ai-alibaba.git agent-runtime
cd agent-runtime
pnpm install --frozen-lockfile
pnpm run build
export PATH="$PWD/bin:$PATH"
agentrt serve
```

Leave this terminal open when you see `Runtime http://127.0.0.1:8100`. The default database is `.agentrt/runtime.db` and local credentials live in `.agentrt/local.env`. Keep this directory out of source control.

## 2. Create a session and submit a task

Open a second terminal in the same repository root. Add `bin` to this terminal’s `PATH` to run the Agent Runtime CLI (`agentrt`). A separate `AGENTRT_HOME` keeps this demo's client profile isolated.

```bash
export PATH="$PWD/bin:$PATH"
export AGENTRT_HOME="$PWD/.agentrt/client"
agentrt connect local
sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env | agentrt login
agentrt --agent review new "Recovery demo"
agentrt --agent review send "build" --request demo-1
agentrt --agent review status
```

Record the returned `sessionId` and `turnId`. The `review` agent requires approval for `build`. Repeat `status` until the task is `waiting` with a pending approval.

## 3. Restart and switch clients

Press Ctrl+C in the first terminal. Keep the working directory and database, and run the same command again.

```bash
agentrt serve
```

Open [Web Chat](http://127.0.0.1:8100/). Sign in locally with `AGENTRT_TOKEN` from `.agentrt/local.env`. Open **Recovery demo**, inspect the arguments and approve the pending call. You do not need to send `build` again.

## 4. Verify the result

The tool may still be running just after approval. If the status is still `waiting`, check `status` again later without approving or submitting a second time.

```bash
agentrt --agent review receipt demo-1
agentrt --agent review status
```

The receipt's `result.turnId` matches the first submission and the final status is `succeeded`. Repeating the same `send` in the same session returns the original receipt. Running `new` creates a different session.

## Why does the same task survive a restart?

[Durable Session](runtime/sessions.md) kept the receipt. [Durable Execution](runtime/scheduling.md) recorded the tool call awaiting approval. After restart, the approval still applies to that call. A compatible worker takes over the Turn and finishes the remaining steps.

Next, [connect your framework](runtime/harnesses.md), [configure a model](runtime/app-server.md), [read the session in TypeScript](sdk/typescript.md) or [start a hosted session](cloud/quick-start.md).
