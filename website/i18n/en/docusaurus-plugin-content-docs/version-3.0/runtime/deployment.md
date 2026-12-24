---
title: "Deploy a shared runtime"
description: "Plan a shared deployment with PostgreSQL, workers and independently scalable services."
---

# Deploy a shared runtime

Deploy a shared runtime when multiple applications need one execution service or tasks must survive application rollouts. Choose the state store first, then place reasoning and tools.

| Topology | Storage and compute | Failure boundary |
| --- | --- | --- |
| App Server | Local SQLite with embedded or child workers | Restart with the same data directory. Powering off pauses local execution |
| Shared runtime | PostgreSQL, service replicas and separate workers | Compatible workers take over. Storage and workspaces must remain accessible |
| Cloud Agents | Platform resources, access and versioning above the runtime | Account for control-plane dependencies and authorization expiry |

![Embedded, standalone and hosted deployments](/img/docs-3.0/architecture-en.svg)

Decide who supplies Workers before sizing replicas. Self-hosted services need Workers matching the Agent. Cloud Agents supplies managed Pi and tool execution environments. Clients can switch endpoints while existing sessions stay with the original service.

## Try the shared topology with Compose

Start in a fresh source directory with Docker Compose v2. The generator creates `.agentrt/config.json` and `.agentrt/local.env` exclusively. Use a separate clean directory if demo files exist. This stack uses a fixture model, PostgreSQL and a separate Spring AI worker on port 8100.

```bash
JOB_URL=http://fixture:9401/jobs node tools/runtime/config.mjs
docker compose --env-file .agentrt/local.env -f deploy/runtime/compose.yaml up -d --build --wait
curl -fsS http://127.0.0.1:8100/readyz
```

Use the `local` direct connection in clients. The standalone runtime exposes APIs. App Server and the platform serve the browser UI. Stop the stack while retaining volumes with the following command.

```bash
docker compose --env-file .agentrt/local.env -f deploy/runtime/compose.yaml down
```

## Scale Session and Execution separately

A server with `AGENTRT_MODE=all` exposes both interfaces. To scale them independently use `session` and `worker` services with the same database writer, tenant definitions and authorization configuration. Expose the session entry point to clients and reserve execution access for trusted workers. Client processes use `AGENTRT_MODE=local|cloud` for connection selection. Keep these environments separate.

## Before serving traffic

Separate user, worker and tool completion credentials. Confirm replacement workers can read existing checkpoints, workspaces and artifacts. Test takeover during approval and deduplication after a lost external acknowledgement. See the [Helm chart](https://github.com/alibaba/spring-ai-alibaba/tree/feat/durable-runtime-standalone/deploy/runtime/helm).
