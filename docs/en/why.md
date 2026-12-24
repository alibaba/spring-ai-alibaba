---
title: "Why durable execution matters"
description: "Understand what survives a disconnected client, a stopped worker and a long wait for an external system."
---

# Why durable execution matters

An agent request can span several model calls, tool invocations and human decisions. A transcript lets someone reread a conversation. To finish an interrupted task, the next worker also needs the model’s decisions, the approved actions and the results already received.

## Three different interruptions

| Interruption | What the user can do | What Runtime keeps |
| --- | --- | --- |
| The terminal closes and the service stays up | Open the session in a browser and follow progress | The receipt, session snapshot and subsequent events |
| The worker exits after a model response | Follow the same task while a compatible worker takes over | Committed decisions, tool arguments and step progress |
| Approval or an external job takes hours | Review the original action later or wait for the result | The call identity, wait condition and confirmed outcomes |

The Turn ID stays the same. A single machine cannot advance local work while powered off. In a shared deployment, progress also depends on available storage, compatible workers and valid grants.

## How do I verify recovery?

Look up the [request receipt](sdk/reference.md) and follow the same Turn. Retrying incomplete inference may incur another model charge. If an external write succeeded but its receipt was lost, resending it could duplicate the effect. Pass a stable execution ID to tools and provide a way to look up or deduplicate operations.

Recovery covers what an integration can record. [Save business state explicitly](runtime/programs.md) and retain workspace files in your application or platform. If you delegate one task from a CLI, the original assistant still owns the surrounding conversation.

[Restart a local service](quick-start.md) to see a task go from waiting for approval to completion.
