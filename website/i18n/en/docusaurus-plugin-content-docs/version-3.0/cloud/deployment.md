---
title: "Self-hosting and operations"
description: "Start a local platform, connect a separate Runtime and check authorization, routing and control-plane outages."
---

# Self-hosting and operations

The local stack includes Gateway, Control Plane, Agent Service, a separate Runtime, Agent Worker, Tool Worker, PostgreSQL, RocketMQ and a fixture model. Expose only Gateway to users. The [local quick start](../quick-start.md) is sufficient for individual recovery experiments.

![Public entry point and private services](/img/docs-3.0/cloud.svg)

Check three paths. Browsers and SDKs reach Gateway. Agent Service calls Runtime with a platform identity. Pi and Hands reach the execution endpoint, the broker and their assigned resources. Verify submission and [task claims](../runtime/dispatch.md), then [reconnect](../runtime/subscriptions.md) through a second client.

## Start a development stack

Work at the [project root](../quick-start.md). Prepare JDK 21, Maven, Go 1.26, Node.js 22.19+, pnpm 11.22, Docker Compose v2 and an extracted RocketMQ 5.5.1 binary release. Point `AGENTSCOPE_JAVA_DIR` at [matching AgentScope Java sources](https://github.com/agentscope-ai/agentscope-java/tree/67e39b3dde535f0e6d908613b5d40ee7db8105d8). Skip the `sdk` step if the corresponding 2.1.0-SNAPSHOT artifacts are already in the local Maven repository.

```bash
make install
tools/managed-native.sh sdk "$AGENTSCOPE_JAVA_DIR"
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh ps
tools/managed-native.sh sdk-info
```

Sign in at `http://127.0.0.1:18080` as `admin` with `CONTROL_PLANE_BOOTSTRAP_PASSWORD` from `cloud-agents/deploy/local/.env`. Create an everyday account and [start a session](quick-start.md). `init` preserves existing credentials. Protect `.env` and `.env.runtime` and generate them separately per environment. `tools/managed-native.sh down` stops services and keeps volumes.

## Connect an external Runtime

The development stack includes the kernel through `cloud-agents/deploy/runtime.yaml`. For an external service use the base `compose.yaml` and prepare storage and identities following [Runtime deployment](../runtime/deployment.md).

| Caller | Settings and checks |
| --- | --- |
| Agent Service | Point `MANAGED_AGENTS_RUNTIME_URL` to the session endpoint. Match `MANAGED_AGENTS_RUNTIME_KEY` to Runtime’s `AGENTRT_PLATFORM_KEY` with at least 32 bytes |
| Agent Worker | Point `AGENTRT_URL` to the execution endpoint. Match permitted tenant, harness and model route to the process. Supply model secrets only to this Worker |
| Tool Worker | Target the execution endpoint with `MANAGED_AGENTS_RUNTIME_URL`. `MANAGED_AGENTS_RUNTIME_HANDS_TOKEN` must allow the configured target, by default `managed-tools` |

## During a control-plane outage

Gateway routes session requests directly to Agent Service. The platform checks user access and task execution separately. Signing out does not cancel accepted work. Grants and releases propagate asynchronously over RocketMQ, so revocation can take time.

- Existing sessions remain accessible with valid grants. Accepted tasks continue with valid execution permits and prepared resources.
- Steps requiring control-plane verification may wait until recovery. New operations can return `503` for missing configuration or unverifiable access. Retry with the original request ID after recovery. Explicit denials require a new grant.
- Query the [live snapshot](api.md) by session ID when the index lags. If tasks remain queued, check Worker routing and execution permits.

## Check the managed engine

New sessions require a compatible Pi 1.10.0 definition, Runtime and Agent Worker. Scale with replicas of that Worker. Republish definitions that used another engine and start a new session to avoid opening incompatible private checkpoints.

[Verify hosted execution](operations.md) before release. In addition to process health, check admission, a Pi worker claim, a successful model call and a tool result returned to the original Turn.
