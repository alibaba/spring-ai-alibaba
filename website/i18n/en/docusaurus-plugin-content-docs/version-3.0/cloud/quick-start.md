---
title: "Your first hosted session"
description: "Initialize an agent from the personal workspace or CLI, submit a request and continue from another client."
---

# Your first hosted session

Start with a Gateway that requires authentication, a platform account and an available model. If needed, follow [self-hosting](deployment.md) first. The addresses below refer to a local Gateway.

## Start in the browser

Open `http://127.0.0.1:18080/personal`, sign in and create a personal agent. The platform prepares an agent, default environment, private memory store and published workspace. Review the model and tools in agent settings and create a session. If you initialized from the CLI, open the existing agent.

## Start from the CLI

Use the [built CLI](../sdk/cli.md). Set `USER_NAME` and `PASSWORD_FILE` to your account and a protected password file. Clear old connection overrides if you previously used a local App Server.

```bash
unset AGENTRT_MODE AGENTRT_URL AGENTRT_TOKEN AGENTRT_TOKEN_FILE
agentrt connect cloud --url http://127.0.0.1:18080
agentrt login --user "$USER_NAME" < "$PASSWORD_FILE"
agentrt spaces
agentrt init
agentrt agent show
agentrt new "First cloud session"
agentrt send "Summarize the current task" --request task-001
agentrt watch
```

`init` finds or creates `personal-default` in the personal space and preserves existing settings. The development stack uses a fixed-response model for connectivity checks. For natural-language tasks, have an administrator configure a real model route and select that alias.

## Continue from another client

Refresh the browser session list and open **First cloud session** as the same user. Stop watching with Ctrl+C. Run `agentrt receipt task-001` and `agentrt status` to compare with the browser. Use `steer` to guide active work and `send` for a separate request.

If a session is missing, compare the Gateway, account, tenant and namespace. Select team spaces with `--tenant` and `--namespace`. Applications can use the [session HTTP API](api.md).
