---
title: "Models, tools and execution environments"
description: "Configure hosted Pi with model routes, workspace tools, sandboxes and device targets."
---

# Models, tools and execution environments

Publishers describe capabilities in an agent version. The platform binds that version to accessible resources. When a session opens, it resolves the release and environment. Inference and tools can run in different places.

![Tool execution locations and result delivery](/img/docs-3.0/tools.svg)

The platform Tool Worker implements the Hands protocol. Use a managed executor or [pair a device](devices.md) to access a local environment. Tool placement determines which files are accessible. The session remains on the platform.

## Check three layers before publishing

| Layer | Check | Verify |
| --- | --- | --- |
| Model | Connection, model alias, Pi version and available budget | Submit a request without tools to test the actual model route |
| Tools | Published workspace, skills, MCP services and approval policy | Compare `agentrt workspace tools` with the agent’s bindings in `agentrt agent tools` |
| Environment | Identity, directory, file and command permissions, or remote targets | Run `agentrt environments` and try a read-only operation in a new session |

## Which component touches business resources?

The workspace describes available files and tools. A sandbox isolates execution. After a restart, a process can only read earlier sandbox files if the environment retains or restores them. Store important outputs in durable storage.

For a private network, run an authorized [Hands worker](../runtime/tools.md) there and keep Pi in the cloud. Verify connectivity and service identity when using an MCP endpoint, then configure approval. A session owner can [pair a device](devices.md) to handle selected files.

## How do changes take effect?

[Publish and adopt a revision](workspace.md) after editing tools or skills, then check a new session. Revoke access through policy. Publishing a new release alone does not remove access from older sessions. Reconcile pending operations by their original execution IDs before issuing another write.
