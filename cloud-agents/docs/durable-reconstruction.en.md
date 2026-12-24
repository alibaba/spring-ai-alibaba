# Managed Agents and Durable Runtime

## Runtime architecture

The standalone Runtime schedules all sessions. Clients use the platform API. Agent Service manages authorization and the session directory. Agent Worker runs managed Pi and scales independently from the session API. Each replica restores the frozen model route, tool permissions and workspace for its current task. The platform enforces approval and tool execution policies.

![Cloud Agents](../../docs/assets/cloud.svg)

Hands checks authorization with Agent Service before starting tools. Resource updates and execution notifications use separate topics.

The managed Workers connect directly to [RocketMQ](cloud-rocketmq.en.md). Free Pi instances receive Turns on a shared Topic. LiteTopics route controls by instance and tool commands and results by execution ID. Each delivery requires a matching Runtime claim. External Workers keep their HTTP long polls. Embedded Workers run in the App Server process.

`platform/RemoteSessions` implements `AgentExecution` and `TurnAdmissions`. The `execution/remote` package signs requests and maps responses. A platform `runId` identifies the same Runtime Turn across Worker attempts. See the [architecture and protocol](../../docs/runtime/architecture.md).

## Session ownership

**Publishing an Agent** records a version and a change notification in one transaction. Agent Service uses the signed release reference to fetch the resource definition on a private connection. It resolves the model, workspace files, tool catalog, default mounts and grants before any Session exists. The shared store holds encrypted execution material and separate access records. The personal owner's private, shared and team configurations have separate bindings. The team configuration requires a valid `team.json`. A release hint after a successful edit lets other clients detect a stale head while RocketMQ delivery is pending.

**Creating a Session** binds a principal, immutable Agent version and resources to a new ID. The caller supplies an idempotency key. Retries reuse the original selection even after a release. The Session starts without a Turn. Only submitting input creates a Turn for Runtime to persist and an Agent Worker to claim. Active Sessions retain their chosen definition while permission changes apply independently.

**Managing a Session** uses Agent Service for metadata, forks, lifecycle changes, queries and SSE. A trigger, AgentTask or Endpoint can supply a correlation ID and a frozen resource contract over the private API. Agent Service retains that binding across retries. Existing contracts from before the upgrade remain readable. Go Team and Workflow orchestration continue to use their own APIs.

**Management queries** use a separate, eventually consistent index. Agent Service saves a versioned summary in the same transaction as a Session change, then sends it over RocketMQ. Control Plane ignores older updates and duplicate deliveries. The summary contains identifiers, title, lifecycle and timestamps. It carries no conversation history, tool output or credentials. Use Agent Service for authoritative state, authorization and execution.

## Sessions during a Control Plane outage

**User access.** Agent Service verifies the login, scope and session membership locally. Authenticated clients can inspect existing sessions, resume SSE with a cursor, submit new Turns, approve requests and cancel work. Revoking a login blocks subsequent requests from that login. CLI and ACP cache routing hints only. Agent Service still authorizes each operation.

**Execution.** Admission records the principal and execution grant. Signing out does not cancel accepted work. Runtime checks grants at claim and commit. Agent Service reconciles active Turn membership asynchronously and rechecks it before tool start. Revocation cannot undo external effects.

Control Plane records changes in a transactional outbox. RocketMQ carries login, account, scope policy and Agent release updates. Agent Service verifies signatures and commits the newest facts to shared storage before acknowledging them. `latestAgentVersion` indicates a published release. Existing sessions keep their frozen definitions. Propagation is asynchronous, so revocation takes effect after delivery.

Interactive access snapshots last one hour. Execution is authorized for up to 24 hours from the most recent policy issuance. Login, API key, membership and task deadlines may expire sooner. Healthy scopes renew every 30 minutes. If missing or expired access cannot be verified, the request returns 503. Explicit denials remain denials.

**New Sessions while offline.** An authenticated owner can open a first Session and additional Sessions against a prepared version while the login and grant remain valid. A published version number alone does not indicate readiness. A missing binding, an unseen version, application credentials, or an explicit environment, device or mount selection may require resource resolution. If unavailable the request returns `503`. Retry using the same idempotency key. Access denials remain in effect.

**Waiting for Control Plane.** Sign-in, resource management and loading the console require Control Plane. Tasks wait at operations such as shared memory, device access or resolving Vault credentials. Memory checks the existing execution ID for a receipt before reissuing an idempotent request. Hands resolves MCP credentials before marking the first dispatch. Background workers resume when the dependency returns. They cannot blindly repeat an ambiguous non-idempotent external effect.

## Execution and recovery

- Agent Service reserves the request ID and records the caller. Runtime persists the input and receipt. After a disconnect, look up the original receipt before retrying with the same request ID and payload.
- A compatible Agent Worker claims the Turn and resumes with the pinned model route and workspace release. Waiting for approval or tools releases the Worker. Subagents execute in separate sessions. The platform returns their results to the parent.
- Tool Worker checks the execution ledger by ID. It reuses completed results. Uncertain external effects require reconciliation. Clients resume committed events with an SSE cursor.
- An unavailable Runtime prevents new admissions. If only Agent Worker is down, Runtime can accept requests and queue Turns until a Worker returns.

## Supported scope

Local deployment uses Spring AI with OpenAI Chat Completions. An independent AgentScope Worker is also available. The platform handles text, queuing, controls, sharing, child approvals, versioned Skills and workspace files, memory, MCP and Sandbox. When a private session is idle, fork a new session from a saved checkpoint or supply the current head to restore the original session. Earlier messages and external effects remain intact. Live previews and synthetic batch tools are unavailable through this integration.

Durable Session manages membership, message history, snapshots and event streams. Durable Execution schedules turns and handles leases, tool waits and recovery. Both commit execution progress and visible messages in one transaction. When deployed with separate listeners, accepted work can continue while the session endpoint is unavailable. Read a fresh snapshot and resume streaming when it returns.

## Development and validation

Follow the [deployment guide](../deploy/README.en.md) to initialize the local stack and build the images. Run `tools/runtime/test-managed.sh` from the repository root to test both JVM Harnesses. Run `node tests/runtime/managed-gateway.mjs` to check Gateway, authorization, sharing and recovery in a disposable Compose project.
