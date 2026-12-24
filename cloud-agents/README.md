# Cloud Agents (Managed Agents)

[中文](README_zh.md) · [Deployment](deploy/README.en.md) · [First session](../docs/en/cloud/quick-start.md) · [API reference](docs/api-reference.en.md)

**Cloud Agents is a self-hosted platform built on Durable Runtime.** Publishers select instructions, models, skills, MCP services and workspaces. The platform supplies a managed Pi fleet. Multiple agents can share compatible Pi replicas.

![Gateway routing, authorization and execution](../docs/assets/cloud.svg)

## Routing and ownership

| Traffic | Path | Responsibility |
| --- | --- | --- |
| Console, resources and webhooks | Gateway → Control Plane | Identity, releases, policy and management indexes |
| `/v1/sessions`, actions and SSE | Gateway → Agent Service | Session directory, access checks, version binding and protocol translation |
| Inference and waits | Agent Service → Runtime ← Pi Worker | Runtime persists turns and checkpoints. Pi runs the harness and calls the model |
| External tools | Runtime ↔ Tool Worker | Runtime tracks calls and results. Hands keeps tool execution records |

Clients use one Gateway URL. Open `/chat.html` for Web Chat and `/personal` for the personal and team workspace. The Go service serves both UIs. Applications use the [Java](../sdk/agent/java/README.md) or [TypeScript](../docs/en/sdk/typescript.md) SDK.

## Dispatch and recovery

![RocketMQ work distribution and targeted delivery](../docs/assets/dispatch.svg)

Pi consumes available work on a shared topic. LiteTopic routes controls by worker instance and tool updates by execution ID. Runtime owns dispatch. Workers still claim work and validate authority. Configuration changes and session indexes travel on separate topics. See [RocketMQ topology](docs/cloud-rocketmq.en.md).

User access and execution grants have separate lifetimes. Existing sessions with valid grants and available resources can progress while Control Plane is offline. Steps that need a platform resource can wait for recovery. New sign-ins, publishing and some management operations require Control Plane. Session APIs expose live progress when management indexes lag.

[Failure boundaries](docs/durable-reconstruction.en.md) · [Event streams](docs/events-and-streaming.en.md) · [Sharing](../docs/en/cloud/collaboration.md) · [Device placement](../docs/en/cloud/devices.md) · [Operations](../docs/en/cloud/operations.md)

## Package names and upgrades

Java modules use `io.ma.managed` as their Maven group and package prefix. The console and DSH plugin use the `@ma` npm scope. Rebuild Java clients with the new coordinates and imports. If you collect timing data with JFR, update your event filters to `io.ma.ManagedStage` and `io.ma.GatewaySessionRoute`.

The optional Kubernetes operator uses `managed.ma.internal/v1alpha1`. Before switching API groups, export existing custom resources and plan a controlled migration of resource references, labels, and finalizers. Installing the new CRDs does not migrate existing resources. Keep the original CRDs until the migration has been verified.
