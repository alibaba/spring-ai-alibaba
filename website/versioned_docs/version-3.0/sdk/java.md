---
title: "Java SDK"
description: "在 Java 服务中保存会话和 Turn 关联，查询快照、读取事件并处理审批。"
---

# Java SDK

这里介绍如何调用已部署的 Agent。在应用内开发和运行 Spring AI 或 AgentScope Agent，请用[原生 Starter](../runtime/java-starters.md)。

Java 客户端通过 `com.alibaba.agentrt.client.AgentConnection` 提供两种连接方式。它可作为现有后端的依赖，执行 Agent 所需的 Worker 仍在服务侧运行。

## 从源码安装

准备 Maven 和 JDK 17 或更高版本，在[源码仓库](../quick-start.md)根目录执行以下命令。

```bash
mvn -pl sdk/agent/java -am install -DskipTests
```

将对应版本加入应用的 `pom.xml`。

```xml
<dependency>
  <groupId>com.alibaba.agentrt</groupId>
  <artifactId>agent-sdk</artifactId>
  <version>2.1.0-SNAPSHOT</version>
</dependency>
```

## 选择一种连接

```java
import com.alibaba.agentrt.client.AgentConnection;

var connection = AgentConnection.local(
    "http://127.0.0.1:8100", () -> System.getenv("AGENTRT_TOKEN"));
```

托管连接通过同一包下的 `ServiceClient` 指定空间。

```java
var connection = AgentConnection.cloud(ServiceClient.builder(endpoint)
    .apiToken(token).tenant(tenant).namespace(namespace).build());
```

## 将任务关联到业务请求

```java
var session = connection.createSession(agentId, "Review");
String sessionId = session.sessionId();
String turnId = session.submit(requestId, input);
```

提交前保存 `sessionId` 与业务请求号。若服务重启或提交响应超时，用已有的 ID 重新打开会话。`findTurn` 未命中时返回 `null`。

```java
var reopened = connection.open(sessionId);
String existing = reopened.findTurn(requestId);
if (existing == null) {
    existing = reopened.submit(requestId, input);
}
var snapshot = reopened.snapshot();
var changes = reopened.events(snapshot.required("cursor").asText(), 100);
```

`events` 获取游标后的**一页**变化。快照和事件保留服务原生字段。解析托管数据时留意 `runId`，本地数据使用 `turnId`。对当前待审批项确认操作人与参数后调用 `reopened.approve(decisionId, existing, interactionId, true)`。审批有独立请求号，不能沿用提交号。

网络调用可能抛出 `IOException` 和 `InterruptedException`。保留中断语义。应用重试前先查询回执，并核对[恢复边界](../runtime/recovery.md)。

### 打开长会话

`snapshot(40)` 返回最近 40 轮以及更早未完成的任务。`historyBefore` 按从新到旧读取更早的消息。继续读取事件时仍使用快照的 `cursor`。

```java
var recent = reopened.snapshot(40);
if (recent.hasNonNull("historyCursor")) {
    var earlier = reopened.historyBefore(recent.get("historyCursor").asText(), 60);
}
```

## 设置设备执行位置

登录[个人会话](../cloud/devices.md)的拥有者可以检查 `placement()`。先展示版本、设备、工具和模型服务地址，用户确认后用同一视图提交。传入的 `changes` 只修改指定条目，值为 JSON `null` 时切回云端。

```java
var session = cloud.open(sessionId);
var view = session.placement();
var changes = JsonNodeFactory.instance.objectNode();
changes.putObject("tools").put("read_file", deviceId);
var placement = session.configurePlacement(view, changes, "placement-1");
var turnId = session.submit("task-2", question, placement.required("revision").asLong());
```

提交时指定预期版本，可避免在其他终端刚调整路由时把内容交给意外的设备。直连本地服务可以查询位置，设备分配要求 Cloud Agents 连接。

## 审阅后导入另一服务

`local` 和 `cloud` 分别是已认证的 `AgentConnection`。`reviewWithUser` 表示应用展示完整预览和获取用户确认的步骤。

```java
var preview = local.open(sessionId).exportContext();
String approvedDigest = reviewWithUser(preview);
var imported = cloud.importSession(preview, approvedDigest, targetAgentId, "transfer-1");
```

客户端在创建新会话前复算摘要。已有新建空会话也可以调用 `importContext(preview, approvedDigest, requestId)`。导入不会自动发起任务。`ManagedSessionClient` 提供同名的会话级操作，首个参数是会话 ID。详见[内容审阅和限制](personal.md)。
