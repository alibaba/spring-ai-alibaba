---
title: "From local development to production"
sidebar_label: "From local to production"
description: "Choose in-process or external workers and check credentials, state versions and recovery requirements."
---

# From local development to production

During development the session endpoint and worker can run on one machine. For production, consider how often the application ships and which network each tool must reach.

Validate [task takeover](dispatch.md) and [client reconnection](subscriptions.md) separately before rollout. Stop a Worker and verify that a compatible instance can take over. Then disconnect a client and resume progress through another session replica. Both checks should preserve the original `turnId`.

## Choose who starts the worker

| Deployment | Process owner | Connection |
| --- | --- | --- |
| Local [App Server](app-server.md) | App Server embeds Pi or TypeScript or supervises a subprocess such as Codex | Clients connect to the local port and keep the session ID |
| In-process Java worker | A starter runs the model and business logic inside your JVM | The submitter and worker connect to the same Runtime with separate credentials |
| External worker | Your team deploys one or more compatible replicas | Workers claim authorized tasks. Applications only need the session endpoint |

For a [standalone deployment](deployment.md), expose the session endpoint to applications and restrict the execution endpoint to trusted workers. Pick one harness that matches your definitions. Multiple agents can share compatible workers. Deploy [Hands](tools.md) separately when tools need private network access.

## Test takeover before release

1. Verify agent ID, definition version, harness, state version and model route. Make the workspace and tool receipts available to replacements.
2. Submit a task requiring approval. Record the session, request and Turn IDs. Wait for the approval item before stopping the original worker.
3. Start a compatible replica with the same permissions. Approve the original call from another client. Check that the original Turn finishes and the expected business effect occurred once.
4. For an incompatible checkpoint format, change `stateVersion`. Keep matching replicas until earlier tasks drain.

Use [Cloud Agents](../cloud/overview.md) to publish instructions, workspaces and tools on platform-managed Pi. You can continue to deploy your own Spring AI application independently.
