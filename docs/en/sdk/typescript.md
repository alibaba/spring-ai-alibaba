---
title: "TypeScript SDK"
description: "Create and reopen sessions, correlate business requests and recover a Turn after losing a receipt."
---

# TypeScript SDK

Use `@agentrt/agent-sdk` to connect to a local App Server or Cloud Agents. After [building from source](../quick-start.md), run the script below from the repository root. It reads the user token from `AGENTRT_TOKEN`.

## Create a session and submit

Save this as `session.mjs`. The optional session ID lets you test reopening after a disconnect.

```js
import { AgentClient } from "@agentrt/agent-sdk";

const client = await AgentClient.connect({
  mode: "local",
  endpoint: "http://127.0.0.1:8100",
  token: process.env.AGENTRT_TOKEN,
});
const session = process.env.SESSION_ID
  ? client.open(process.env.SESSION_ID)
  : await client.createSession({ agentId: "review", title: "SDK demo" });

const requestId = "sdk-demo-1";
console.log({ sessionId: session.sessionId, requestId });
const previous = await session.receipt(requestId);
const result = previous.found
  ? previous.result
  : await session.submit("build", { requestId });
console.log({ turnId: result.turnId });
console.log((await session.snapshot()).turns);
```

```bash
export AGENTRT_TOKEN="$(sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env)"
node session.mjs
SESSION_ID='replace-with-printed-id' node session.mjs
unset AGENTRT_TOKEN
```

Both calls should print the same `turnId`. Persist `sessionId` and `requestId` with the business record before sending. After a timeout, check the receipt and retry with the same ID and original input only if missing. Generate a new ID for a new user request.

To display a long session, pass `fromSnapshot: true, includeMessages: true, windowSize: 40` to `session.watch`. Fetch older messages with `historyCursor` while keeping the live subscription open. See [event streaming](events.md) for the full example.

## Connect to a hosted agent

```ts
const cloud = await AgentClient.connect({
  mode: "cloud", endpoint, token, tenant, namespace,
});
const shared = await cloud.createSession({
  agentId, title: "Release review", collaborative: true,
});
await shared.share(username, "approver");
```

Use a [published agent](../cloud/agents.md) and credentials for that space. `client.cloud` and `session.cloud` expose platform extensions and are `undefined` for local connections. Follow subsequent changes with [watch](events.md).
