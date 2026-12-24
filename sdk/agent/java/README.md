# Agent SDK for Java

Use `AgentConnection.local(endpoint, () -> token)` for a local App Server and `AgentConnection.cloud(serviceClient)` for a Cloud Agents workspace. Both support `createSession`, `open`, `submit`, `findTurn`, `snapshot`, `events`, `approve`, `steer` and `cancel`. Submission returns a Turn ID. Snapshots and event pages preserve native service fields.

```java
import com.alibaba.agentrt.client.AgentConnection;

var connection = AgentConnection.local(endpoint, () -> System.getenv("AGENTRT_TOKEN"));
var session = connection.open(sessionId);
var turnId = session.submit(requestId, input);
var snapshot = session.snapshot();
```

## Restoring a long session

`session.snapshot(40)` returns the last 40 turns and older unfinished work. Page through history independently of the event stream.

```java
var recent = session.snapshot(40);
var changes = session.events(recent.required("cursor").asText(), 100);
if (recent.hasNonNull("historyCursor")) {
    var earlier = session.historyBefore(recent.get("historyCursor").asText(), 60);
}
```

Use `findTurn(requestId)` after a lost submission response. Advance the event cursor only after applying the page. See the [Java guide](../../../docs/en/sdk/java.md).

## Managed Agents Java client

Use `ServiceClient.managedSessions()` to access Managed Agents. The platform assigns the session ID and binds an Agent version and environment at creation. Clients can share the session ID to read snapshots, stream updates and control tasks. Each client must provide its own credentials and select the tenant and namespace that own the session.

Java 17 client for the public Agent Service API. The module depends on the Runtime client and Jackson.
it does not depend on Spring, Harness, or the Service server modules. Maven
coordinates are `com.alibaba.agentrt:agent-sdk`; select the Java revision
in the Service release manifest. Local artifacts and release packaging do not
confirm publication to a Maven repository.

Build and install from the repository root:

```bash
mvn -T1 -pl sdk/agent/java -am install
```

```java
import com.alibaba.agentrt.client.ServiceClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;

var mapper = new ObjectMapper();
var client = ServiceClient.builder(System.getenv("BASE_URL"))
        .apiKey(System.getenv("APPLICATION_API_KEY"))
        .tenant("my-tenant")
        .namespace("my-namespace")
        .build().managedSessions();
var definition = mapper.createObjectNode().put("agent", "agent-id")
        .put("environmentId", "environment-id");
var session = client.create(definition, "create-order-123");
var sessionId = session.path("id").asText();
var cursor = session.required("snapshot").required("cursor").asText();
var turn = client.submit(sessionId, mapper.getNodeFactory().textNode("Summarize this order"), 20, "turn-order-123");
var turnId = turn.path("runId").asText();
try (var events = client.stream(sessionId, cursor)) {
    for (var event = events.nextEvent(); event != null; event = events.nextEvent()) {
        // Apply the event, then persist event.path("cursor").asText().
        if (turnId.equals(event.path("turnId").asText())
                && Set.of("run.succeeded", "run.failed", "run.cancelled")
                        .contains(event.path("type").asText())) break;
    }
}
```

For an authorized human caller use `apiToken(...)` instead of `apiKey(...)`.
For local development without authentication, omit both. The client sends the
original identity and rejects HTTP redirects. It never accepts a Service internal
token. Calls block: run them on application threads, never reactive event-loop
threads.

Use `session(id)` for `GET /v1/sessions/{id}`. The `submit`, `steer`, `respond`, `cancel` and `run` methods use `POST /v1/sessions/{id}/requests`. The receipt's `runId` identifies the logical Turn. For a tool confirmation, use the pending entry's `id` and logical `turnId` from `snapshot.projection.interactions`. Reuse the request key on retries.

`stream(id, cursor)` resumes at `/events/stream`. Save the cursor after applying each event. Reconnect with that cursor on disconnect and fetch a new snapshot if it expires. Check the final state with `run(id, turnId)`. Cancellation can still be in progress after acceptance.

## Personal workspaces and the default Agent

Use a user token and an authorized personal namespace. Both clients share the same identity.

```java
var service = ServiceClient.builder(endpoint).apiToken(token)
        .tenant(tenant).namespace(personalNamespace).build();
var resources = service.managedResources();
var profile = resources.ensurePersonalAgent("My Assistant", "default", requestId);
var definition = profile.required("definition");
var store = definition.required("defaultMemoryStoreIds").required(0).asText();
var memories = resources.memories(store);
var sessions = service.managedSessions();
```

Repeated initialization preserves the existing Agent. Each new session loads the user-managed `profile.md` from the personal store (8192 bytes maximum). The Agent can use the memory tool to access other documents on demand. Use version 0 to create a document with `putMemory` and the last `headVersion` to edit it. Deletion preserves prior session context.

`writeFile`, `putSkill` and `setTools` edit the workspace draft. Pass both complete lists, `tools` and `mcpServers`, to `setTools`. Call `publish`, then pass the published revision and expected Agent version to `adoptWorkspace`. Only new sessions use the updated binding.

`bootstrap` returns the current view and capabilities. Use `history`, `runs` and `events` to read messages, runs and events respectively. On response loss, the SDK checks the original request ID. If the result is still uncertain, check `receipt` before retrying.

### Personal devices

Sign in as the owner of an idle private root session. Start the paired CLI with `agentrt device run DEVICE --session SESSION`. Add `--allow-write` for create-only text files or `--inference` to offer compatible Pi model steps. Inspect the device, model endpoint, supported tools and blockers returned by `placement()` before confirming.

```java
var connection = AgentConnection.cloud(service);
var session = connection.open(sessionId);
var reviewed = session.placement();
var changes = JsonNodeFactory.instance.objectNode();
changes.putObject("tools").put("read_file", deviceId);
var placement = session.configurePlacement(reviewed, changes, "placement-1");
session.submit("task-1", question, placement.required("revision").asLong());
```

The caller can set `harnessDevice` independently or clear a placement with JSON null. The cloud owns the execution journal and validates every device result. Device file operations require approval. Review the target path and text before sharing data with the device or returning content to the cloud.

For the dedicated read-only route, use the pairing flow below.

Use `resources.devices()` in your personal namespace and pass the selected `deviceId` in the JSON body of `managedSessions().create`. Omit it to keep all tools hosted. A paired CLI handles approved `device_read_file` calls for that session. Inference and other tools stay on the platform. Each approval sends the selected text file to the platform and model.

`resources.pairDevice(name)` returns an ID and a one-time credential for a device client. Keep the credential out of logs. If the response is lost, inspect the device list and revoke the unused registration before pairing again. `resources.revokeDevice(id)` invalidates the credential and denies outstanding reads. Previously submitted results remain in the session.

### Reviewed context transfer

Use separate source and destination `AgentConnection` instances. Show the full export to the user. Pass the digest they confirmed to the destination.

```java
var preview = source.open(sessionId).exportContext();
String confirmed = reviewWithUser(preview);
var imported = destination.importSession(preview, confirmed, agentId, requestId);
```

The client checks the digest before creating a new private session. Importing selected completed exchanges starts no inference or tools. An existing empty session can receive `importContext(preview, confirmed, requestId)`. Source leases, approvals, credentials and native checkpoints stay at the source.

## Shared sessions

Build the client with `.apiToken(userToken)` and your personal namespace. Set `definition.put("collaborative", true)` before `client.create`. Invite an existing account with `client.invite(sessionId, username, "contributor", expiresAt, requestId)`. The expiry is a Unix timestamp in milliseconds. Use `members(sessionId)` to find the account ID for `revoke(sessionId, userId, requestId)`. Viewers can read, contributors can submit and steer, and approvers can respond to a pending interaction on its original Run. Each member connects with their own login and personal namespace.

`connectChannel` returns a one-time credential scoped to the current participant and session. Save it securely. Use `disconnectChannel` to invalidate it. See [shared session operations](../../../cloud-agents/docs/api-reference.en.md#shared-sessions).

## Super Agent

Get the session client via `client.managedSessions()`. Find a child with `taskTree(rootSessionId, rootRunId)` and pass its node to `respondTask`, `steerTask` or `cancelTask`. Supply the root session ID as the first argument. Page through progress and pending reviews across sessions with `inbox(options)`.

Use `createTrigger`, `triggers`, `fireTrigger` and `disableTrigger` for personal session automation. Reuse the request ID and external event ID on retries. See the [API reference](../../../cloud-agents/docs/api-reference.en.md) for fields and permissions.

## Other execution families

The flat `ServiceClient` API below remains for other execution families. Its Session,
command and export contracts are distinct from the native Managed protocol; no automatic
fallback or compatibility translation is performed.

Session/Turn reads, keyset lists, capabilities, snapshots, resource pages, event
pages and SSE, action answers, steer, inject, cancel, resume, tool/workspace
recovery receipts, lifecycle receipts, usage, files, artifacts and Session
Webhooks use the current Agent Service routes. Inspect capabilities before file input.
`budget(session)` reads desired and applied settings plus indexed usage.
`setBudget(session, limits, revision)` returns accepted settings; pass the current
revision to prevent lost updates (`412`). Limits apply before the next model call.
`restoreCheckpoint(...)` and `fork(...)` return a durable 202 command; poll `command(...)` for completed/rejected. Both roots require interact permission, settled Turns and inputs. Admission is paused during bounded validation, and journal commit witnesses make retries safe.

`checkpoints(session, after, through, limit)` lists metadata through Agent Service.
Keep `as_of` as `through`, and advance using `next_cursor` while `has_more` is true,
including empty pages. Raw recovery state is never returned.

`exportEvents(session, turn, after, through, limit)` streams a finite public NDJSON
window (limit 1..1000). Pass a snapshot's `as_of` as `through` to pin the history.
Read `nextEvent()` until it returns null, then use `nextCursor()` with the same
`throughCursor()` if `hasMore()` is true. Close each window with try-with-resources.
On failure, resume from the last applied event cursor; do not advance to the window's
next cursor. Truncated records and unexpected record counts fail explicitly.

Keep `snapshot_id` while paging a snapshot, then reconnect SSE from its `as_of`
cursor. A command receipt is checked against the requested Turn. Network retries
are explicit; reuse the same idempotency key and input. Archive/delete return an
accepted lifecycle operation; query `lifecycleCommand(...)` for its receipt.

Each request, including its response body or SSE connection, has a total deadline
(default 30 seconds). Close streams when consumption stops; reconnect from the
last applied cursor after timeout or EOF. Limits are 16 MiB for JSON and uploads,
1 MiB for errors and individual SSE events, and 100 MiB for buffered file/artifact
downloads. Streaming large downloads and a broader client failure matrix remain
in the test/implementation backlog.

Representative real Agent Service/PostgreSQL fixture:

```bash
mvn -T1 -pl sdk/agent/java -am package -DskipTests
mvn -T1 -pl sdk/agent/java -am package -DskipTests dependency:build-classpath \
  -Dmdep.outputFile=target/client-classpath.txt
```

Then run `cloud-agents/tests/orchestration_runtime_team_smoke.py` with a dedicated loopback
PostgreSQL schema as documented in that fixture. Build Agent Service, Go binaries and
the DSH SDK first. The fixture uses a local configuration source and fenced fake
Host, and stops its seed control plane before execution; it does not call a model
provider.

`trace(session, after, through, limit)` reads privileged native history when the
server enables it and the caller has a current human trace grant. Use its
`next_seq` with the same `as_of_seq` watermark. Application keys cannot use it.
