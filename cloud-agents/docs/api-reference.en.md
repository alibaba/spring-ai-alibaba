# Session API

The Session API uses Durable Runs, signals, checkpoint positions and event cursors directly. Go Control Plane owns platform management under `/api/v1/**`. Use a stable `Idempotency-Key` for mutations and retry an uncertain response with the same body/key. JWT/API-key and namespace authorization remain platform concerns.

Agent Service creates and owns the Session. Use `{"agent":"AGENT_ID"}` for the current release or `{"agent":{"id":"AGENT_ID","version":3}}` for a pinned release. Reusing a creation key with different input returns `409`. If a required binding cannot be verified, retry `503` with the original key. A successful create returns a Session ID. Submit a separate request to start inference.

`GET /api/v1/agents/{agentId}/session-index?limit=50&offset=0` returns the caller's management summaries in `data`. This Control Plane index can lag after a disconnection. Use `GET /v1/sessions/{id}` for current state.

| HTTP | Contract |
| --- | --- |
| `POST /v1/sessions` | `{ "agent":"AGENT_ID", "environmentId":"ENV_ID", "title":"...", "metadata":{} }` |
| `GET /v1/sessions?after=...&limit=100` | Use `summary=true` for authorized summaries only |
| `GET /v1/sessions/{id}` | Metadata and snapshot. Optional `windowSize` from 1 to 250 keeps older unfinished turns visible |
| `POST /v1/sessions/{id}/requests` | `{ "operation":"submit", "payload":{ "input":"Hello" } }` |
| `GET /v1/sessions/{id}/events?cursor=...&limit=100` | `{events,cursor,highWatermark}` |
| `GET /v1/sessions/{id}/events/stream` | SSE; `Last-Event-ID` or `cursor` resumes committed events |

| operation | payload |
| --- | --- |
| `submit` | `input` (text or Durable structured content), optional `maxModelCalls` |
| `run` | `runId` |
| `snapshot`, `capabilities`, `session` | `{}` |
| `runs` | `cursor` and `limit` return `{items,cursor}` |
| `history` | `cursor` and `limit` page through messages and tool summaries. Use `history()` or `listMessages()` in the SDK. Use `listEvents()` with a separate event cursor for updates |
| `interactions` | `runId`; pending interaction list |
| `steer`, `inject` | `runId`, `input` |
| `convertQueuedToSteer` | `sourceRunId`, `targetRunId`, `expectedInputRevision` from the queued run's `inputRevision` |
| `respond` | `runId`, `interactionId` (Interaction.id), `response` (boolean confirmation or manual tool JSON) |
| `resume` | `runId`, `waitingKey`, `expectedRevision` |
| `signal` | `runId`, extension `key` (`x.*`), `value` |
| `withdraw` | `runId`, `signalId` |
| `cancel` | `runId` |
| `receipt` | `requestId` |
| `checkpoints` | Optional `after` and `limit`. Items include `position` and the current `headPosition` without private state |
| `restore` | Idle private session. Supply the target `position` and current `expectedPosition`. A stale head returns 409 |
| `fork` | Supply `position` to create a new session from a checkpoint of an idle private session |
| `metadata` | `title`, `metadata` |
| `lifecycle` | `state`: `active`, `archived`, `deleted` |
| `file.put` | `name`, `mediaType`, `base64` (up to 8 MiB decoded) |
| `file.get`, `file.content`, `artifact.get`, `artifact.delete` | `id` |
| `files`, `artifacts` | `after`, `limit`; response `{data,nextCursor}` |
| `artifact.publish` | `fileId` |
| `placement` | Signed-in owner. Returns a revision, current execution locations, eligible tools, online devices and blockers. |
| `configurePlacement` | On an idle personal root session, send the complete `tools` map, `harnessDevice` or null, `expectedPlacementRevision` and `confirmDevices`. Requires the signed-in owner and interaction permission. |
| `exportContext` | Signed-in owner of a private idle session. Select up to 32 completed main-thread `turnIds` or use `limit` (default 8). Optional `summary` and text `resources`. Returns a preview and digest. |
| `importContext` | Signed-in owner with interaction permission. Send `context` and `confirmedDigest` to a fresh private session once. Carries selected text only. Active executions and credentials remain at the source. |
| `budget` | `{}` |
| `budget.set` | `maxModelCalls`, `expectedRevision` |
| `usage` | optional `runId` |

`submit` returns `requestId` and `runId` and means admission, not completion. Use `run` to read terminal status and structured output. An SSE frame ID is an opaque cursor; its data is a Durable Event with a decimal string sequence. Native journal positions are not event cursors.

Local inference previews work within one Agent Service instance. For cross-replica previews or remote tool output, configure Agent Service and Tool Worker with the same `MANAGED_AGENTS_DURABLE_LIVE_EVENTS_REDIS_URI` and channel.
Select previews with `?deltas=MESSAGE,THINKING,TOOL_ARGUMENTS,TOOL_OUTPUT` on the SSE path.
Preview frames carry event and data fields. Only committed frames have a cursor.
`thinking.delta` is a connection-time preview. Managed Agents does not retain thinking in
public messages by default. The stream closes when its authorization expires or a scheduled
policy check rejects access.
Reconnection starts a new live subscription. Read final messages and tool outputs through
their Durable event contracts.

Archive prevents new work. Delete cancels work before Sandbox cleanup and retains ledger evidence. Approval requires a pending interaction; existing receipts may be retried. Restore requires an idle Session and matching definition version; it does not undo external effects. Uploaded files are independently managed resources; automatic file_id injection into user messages is not supported.

Agent Service authorizes requests and forwards commands to the independent Durable Runtime. Managed Pi Workers claim Turns and invoke the configured model. Clients need no model credentials. Controls return Durable
CommandReceipt; accepted is not applied. The framework transaction validates responses;
there is no platform read-before-write approval or raw interaction-signal path. Queued
cancellation is immediately terminal; active cancellation still verifies external outcomes.
SSE close never cancels work; midstream resync requires a fresh snapshot and reconnect.
Omit the event cursor to read from the retained beginning; an empty string is invalid.
Public input records requestId/inputKind; responses also record interactionId.

## Managed engine

Omit `harness` and `harnessVersion` on publication and update. Control Plane includes the managed Pi version in the definition digest. A request for another engine or version returns HTTP 400. Read the published engine from `GET /api/v1/agents/{agentId}/definition` and the actual session binding from `executionResources.harness` and `executionResources.harnessVersion`. Older records can lack a version. Draining sessions still accept approval replies and retries of admitted requests. New submissions and forks on an old binding return HTTP 409. During a deployment-wide admission pause, new sessions and submissions return HTTP 503. Retry accepted requests with the same idempotency key and body.

## Shared sessions

In your own personal namespace, create a managed session with a user login and `"collaborative":true`. Existing private history cannot be shared. By default the shared Agent uses the selected model, a separate prompt, and only `request_review`. It does not mount personal instructions, memory, workspaces, skills, MCP connections, vaults or devices. Participants use their own personal namespace and login. A session link grants no access.

The owner can invite members and cancel work. A `viewer` can follow the entire conversation. A `contributor` can also submit and steer. An `approver` can instead respond to a pending decision. Competing responses resolve the same interaction once. Read the current `role`, `authors` by Run ID and `snapshot` from the session. Recheck `capabilities` when reconnecting.

| Operation on `POST /v1/sessions/{id}/requests` | Payload | Result |
| --- | --- | --- |
| `members` | `{}` | Role and channel bindings. Only the owner sees the member list and other members’ bindings. |
| `invite` | `username`, `role`, optional `expiresAt` | Grant or replace access by account name. Returns `user`. |
| `revoke` | `user` | Remove a member and invalidate their bindings. |
| `connectChannel` | `channel`, `subject`, optional `expiresAt` | Create a binding for the current user. Save the one-time `token` securely. |
| `disconnectChannel` | `id` | Revoke a binding by ID. |

Expiry is in epoch milliseconds, defaults to seven days, and is limited to 90 days and the membership lifetime. Replacing a role invalidates prior bindings. If the token response is lost, list bindings, disconnect the old one and create a new one. An authenticated bridge must verify the provider signature and sender before using that binding’s bearer token. Scope retries to the binding and provider message ID.

In a personally owned DingTalk or Feishu direct chat, pair via `/bind CODE`. Use `/session ID send TEXT`, `/session ID status [RUN_ID]`, or `/session ID approve RUN_ID INTERACTION_ID`. Replace `approve` with `reject` to decline. Group chats and unpaired senders cannot use these commands.

## Team tasks

Create a session in the owner's personal namespace with `{"agent":"AGENT_ID","collaborative":true,"teamwork":true}`. Publish `team.json` in the selected workspace version first. Only declared team knowledge and specialist instructions enter the shared context. Each specialist has either no business tools or the single approval-gated `team_create_issue` tool. Ordinary shared sessions retain their existing resource policy.

```json
{
  "knowledge": "Release checklist",
  "roles": {
    "research": { "instructions": "Review the checklist." },
    "review": { "instructions": "Propose one issue.", "createIssue": true }
  },
  "maxParallel": 4,
  "maxModelCalls": 100,
  "timeoutSeconds": 86400,
  "reviewSeconds": 0,
  "approvalSeconds": 1800
}
```

Use 1–8 role names matching `[a-z][a-z0-9_]{0,31}`. The limit for the file is 32 KiB. The sample shows the default limits. An oversized batch of delegations fails. The root and its specialists share a model budget and deadline. `reviewSeconds` delays dispatch after approval. `approvalSeconds` must exceed this delay.

A team `usage` request with `runId` counts model attempts across the root and its delegated Turns. `teamAudit[].budget.used` uses the same total. Replaying an acknowledged commit costs no attempt. A lost in-flight request that must be sent again consumes another attempt. Only the platform can attach a child to this budget.

Send requests through the root session. In addition to `taskTree`, `respondTask`, `steerTask` and `cancelTask`, the following operations are available with a user login.

| Operation | Payload | Access and result |
| --- | --- | --- |
| `teamAudit` | `{}` | Owner or approver. Returns decision history, original arguments, evidence and team usage. |
| `reconcileTask` | `rootRunId`, `sessionId`, `runId`, `executionId`, `revision` | Owner or approver. Queries the original effect. A caller cannot set the outcome. |
| `reauthorizeTask` | Same reference and current revision | Owner or approver. Recheck a missing effect before reusing the original execution ID. A revoked initiator cannot proceed. |
| `retryTask` | `rootRunId`, `sessionId`, `runId` | Owner. Once the router has summarized the results, retry a failed specialist without business tools, using the original input. One additional Turn per failed attempt. |

The reference uses the child's session and Turn. `usage` with a root `runId` includes child calls and retries. `UNKNOWN` means a dispatch may have reached the provider. After a negative lookup at least 15 seconds after dispatch, `NOT_FOUND` requires an explicit decision. `REAUTH_REQUIRED` indicates that permission or approval expired before dispatch. A confirmed receipt links the private Issue in the owner's space to the root session and original execution ID. The deduplication guarantee applies to this provider.

## Super Agent, task trees and inbox

Publish `subagents/<name>.md` in a personal workspace and start a new session. The router can issue several `agent__<name>` calls in a single Turn and summarize both successes and failures when the child sessions finish. `start_job` returns a background task ID immediately. Completion queues a separate reporting Turn in the original session. The router can inspect work with `list_jobs` and `get_job`, and send further instructions through `update_job` after confirmation. Cancelling the parent Turn cancels outstanding joined tasks. Cancel detached jobs separately.

Send these operations to `POST /v1/sessions/{root}/requests`. Use the root session ID in the URL. A child reference consists of the node's `rootRunId`, `sessionId` and `runId`. The service checks root permissions and the recorded parent links.

| operation | payload | Purpose |
| --- | --- | --- |
| `taskTree` | Optional `runId` | Rebuild the tree using parent session and Turn IDs. Inspect results, errors, human interactions and the background `reportRunId`. |
| `respondTask` | Child reference, `interactionId` and boolean `response` | Approve or deny a child request. |
| `steerTask`, `cancelTask` | Child reference, plus `input` for steering | Send an instruction or cancel the selected task. |
| `createTrigger` | `kind`, `input` and `at` for timers | Use epoch milliseconds for `once`. For `interval` also supply `everyMs` (at least 1000). Use `event` for external delivery. |
| `triggers`, `disableTrigger` | `{}` or `{"id":"…"}` | List triggers or disable one. |
| `fireTrigger` | `id`, `eventId`, optional `text` | Forward an authenticated event. Retry with the same event ID and content on the same trigger to obtain the same Turn. |

Only the signed-in owner of a personal session can manage triggers. The limit of 100 per session includes completed and disabled records. Missed intervals coalesce into one run on recovery. Archiving disables active triggers.

### Session directory and inbox

A signed-in user calls `POST /v1/sessions/inbox`. API keys and channel credentials cannot read this index. `limit` is 1–100 (default 40). Keep filters unchanged and pass `nextCursor` as `after` until exhausted, including on empty pages. Results are permission-checked, eventually consistent projections. A concurrent update can move an entry to an earlier page. Refresh the first page and deduplicate by ID.

| View | Filters and response |
| --- | --- |
| `recent` | `q` searches title or ID. Use `agentId`, `sharedOnly`, `lifecycle` (active, archived, all) and `filter` (all, unread). Items include `sessionId`, `updatedAt` and `unreadCount`. |
| `tasks` (default) | `filter` accepts all, pending, notifications or unread. Search by title, session, worker, issue or Run. `sessionId` and `rootRunId` locate the root. `taskId`, `runId`, `interactionId` and `reason` locate work. `issueId` links a confirmed write. |

Send `read: [noticeId]` to mark a notice read without approving it. `notifications: false` disables reminders and suppresses subsequent delivery claims. The control plane owns business actions at `GET /api/v1/inbox?tenant=…&namespace=…&view=action` with its own `cursor`. Opening a task checks the current grant again.

### Channel delivery

A paired Feishu or DingTalk direct message to `/session ID send …` can submit to the owner's personal session or an authorized shared session. The scheduler keeps the original Run through approvals. It returns only a status summary and a status command, with an authenticated link if an HTTPS public URL is configured. A per-Run record survives disconnects independently of task execution.

Use `POST /v1/sessions/{id}/requests` with the operations below.

| Operation | Payload | Access and behavior |
| --- | --- | --- |
| `deliveries` | optional `after` | Owner or original contributor. Up to 50 accessible records per page. |
| `claimDelivery` | `runId` | Original connector only. Only a new lease includes `lease`, `summary` and `link`. Use `id` for provider deduplication. |
| `ackDelivery` | `runId`, `lease` and one of `receipt`, `failed: true` or `uncertain: true` | Repeat the same acknowledgement after a lost response. Confirmed failures back off and stop after six failures. Unknown outcomes require reconciliation. |
| `retryDelivery` | `id`, `runId`, `attempts` | Owner only. Verify the provider before releasing FAILED or UNCERTAIN. Reuses the Run. |

A lease lasts 45 seconds. Poll WAITING and RETRY, respecting `nextAttempt`. Stop on DELIVERED or SUPPRESSED. A provider without deduplication cannot guarantee exactly-once visibility. The DingTalk bridge stops for review if a send may have succeeded.
