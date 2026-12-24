---
title: "Java SDK"
description: "Track a session and Turn in a Java service, query snapshots, read events and handle approvals."
---

# Java SDK

This page covers calling a deployed Agent. Use the [native starters](../runtime/java-starters.md) to develop and host a Spring AI or AgentScope Agent in your application.

The Java client exposes two connections through `com.alibaba.agentrt.client.AgentConnection`. Add it to an existing backend. Agent Workers run on the service side.

## Install from source

Use Maven and JDK 17 or later. Run this at the [source repository](../quick-start.md) root.

```bash
mvn -pl sdk/agent/java -am install -DskipTests
```

Add the matching version to the application’s `pom.xml`.

```xml
<dependency>
  <groupId>com.alibaba.agentrt</groupId>
  <artifactId>agent-sdk</artifactId>
  <version>2.1.0-SNAPSHOT</version>
</dependency>
```

## Choose one connection

```java
import com.alibaba.agentrt.client.AgentConnection;

var connection = AgentConnection.local(
    "http://127.0.0.1:8100", () -> System.getenv("AGENTRT_TOKEN"));
```

For a cloud connection, select a space with `ServiceClient` from the same package.

```java
var connection = AgentConnection.cloud(ServiceClient.builder(endpoint)
    .apiToken(token).tenant(tenant).namespace(namespace).build());
```

## Associate a task with a business request

```java
var session = connection.createSession(agentId, "Review");
String sessionId = session.sessionId();
String turnId = session.submit(requestId, input);
```

Save `sessionId` and the business request ID before submission. After restart or a response timeout, reopen by ID. `findTurn` returns `null` if the receipt is missing.

```java
var reopened = connection.open(sessionId);
String existing = reopened.findTurn(requestId);
if (existing == null) {
    existing = reopened.submit(requestId, input);
}
var snapshot = reopened.snapshot();
var changes = reopened.events(snapshot.required("cursor").asText(), 100);
```

`events` reads **one page** of changes after the cursor. Snapshot and event payloads retain native fields. Look for `runId` in cloud responses and `turnId` locally. After checking the actor and arguments of a pending approval, call `reopened.approve(decisionId, existing, interactionId, true)`. Give the decision its own request ID.

Network calls can throw `IOException` and `InterruptedException`. Preserve interruption semantics. Check the receipt and [recovery boundaries](../runtime/recovery.md) before retrying.

### Open a long session

`snapshot(40)` returns the last 40 turns and older unfinished work. `historyBefore` reads earlier messages in reverse chronological order. Keep the snapshot's `cursor` for subsequent events.

```java
var recent = reopened.snapshot(40);
if (recent.hasNonNull("historyCursor")) {
    var earlier = reopened.historyBefore(recent.get("historyCursor").asText(), 60);
}
```

## Assign work to a personal device

The signed-in owner of a [personal session](../cloud/devices.md) can inspect `placement()`. Show the revision, devices, tools and model endpoint to the user. Submit the same view after confirmation. The `changes` object only updates listed entries. A JSON `null` restores the selected route to the cloud.

```java
var session = cloud.open(sessionId);
var view = session.placement();
var changes = JsonNodeFactory.instance.objectNode();
changes.putObject("tools").put("read_file", deviceId);
var placement = session.configurePlacement(view, changes, "placement-1");
var turnId = session.submit("task-2", question, placement.required("revision").asLong());
```

Passing the expected revision prevents dispatch to an unexpected device when another client changes the route. A local connection can inspect placement. Assigning devices requires Cloud Agents.

## Import reviewed context into another service

`local` and `cloud` are authenticated `AgentConnection` instances. Supply `reviewWithUser` to present the entire preview and retrieve the confirmed digest.

```java
var preview = local.open(sessionId).exportContext();
String approvedDigest = reviewWithUser(preview);
var imported = cloud.importSession(preview, approvedDigest, targetAgentId, "transfer-1");
```

The client recomputes the digest before creating a session. A new empty session can also receive `importContext(preview, approvedDigest, requestId)`. Import starts no work. Equivalent session-level operations on `ManagedSessionClient` take the session ID as their first argument. See [review and transfer limits](personal.md).
