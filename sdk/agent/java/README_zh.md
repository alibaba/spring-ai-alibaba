# Java Agent SDK

通过 `AgentConnection.local(endpoint, () -> token)` 接入本地 App Server，或通过 `AgentConnection.cloud(serviceClient)` 接入 Cloud Agents。两种模式共用 `createSession`、`open`、`submit`、`findTurn`、`snapshot`、`events`、`approve`、`steer` 和 `cancel`。提交后统一返回 Turn ID，快照与事件页保留服务原生字段。

```java
import com.alibaba.agentrt.client.AgentConnection;

var connection = AgentConnection.local(endpoint, () -> System.getenv("AGENTRT_TOKEN"));
var session = connection.open(sessionId);
var turnId = session.submit(requestId, input);
var snapshot = session.snapshot();
```

## 长会话恢复

`session.snapshot(40)` 返回最近 40 轮和更早的未完成任务。读取消息历史和接收新事件需要分别保存两个游标。

```java
var recent = session.snapshot(40);
var changes = session.events(recent.required("cursor").asText(), 100);
if (recent.hasNonNull("historyCursor")) {
    var earlier = session.historyBefore(recent.get("historyCursor").asText(), 60);
}
```

用 `findTurn(requestId)` 查找提交超时的任务。读事件时只在处理成功后推进游标。详见 [Java 指南](../../../docs/zh/sdk/java.md)。

## Managed Agents Java 客户端

通过 `ServiceClient.managedSessions()` 调用 Managed Agents。会话由平台分配 ID，创建时绑定 Agent 版本和环境。多个客户端可以用同一会话 ID 读取快照、订阅事件和操作任务。每个客户端都要提供自己的访问凭据，并选择会话所在的租户与命名空间。

Java 17 的 Agent Service 公开 API 客户端，依赖 Runtime 客户端和 Jackson，不依赖 Spring、Harness
或服务端模块。Maven 坐标为 `com.alibaba.agentrt:agent-sdk`，版本选用 Service
发布清单中的 Java revision。本地制品及发布打包结果不代表 Maven 仓库已经发布。

在仓库根目录构建并安装：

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
var turn = client.submit(sessionId, mapper.getNodeFactory().textNode("总结这个订单"), 20, "turn-order-123");
var turnId = turn.path("runId").asText();
try (var events = client.stream(sessionId, cursor)) {
    for (var event = events.nextEvent(); event != null; event = events.nextEvent()) {
        // 应用事件成功后持久化 event.path("cursor").asText()。
        if (turnId.equals(event.path("turnId").asText())
                && Set.of("run.succeeded", "run.failed", "run.cancelled")
                        .contains(event.path("type").asText())) break;
    }
}
```

已授权用户使用 `apiToken(...)` 替代 `apiKey(...)`；免鉴权本地开发可省略两者。
客户端保留原始身份，拒绝 HTTP 重定向，不接收 Service 内部 token。调用会阻塞，
应放在应用线程执行，不能放在响应式 event-loop 上。

`session(id)` 对应 `GET /v1/sessions/{id}`。`submit`、`steer`、`respond`、`cancel` 和 `run` 通过 `POST /v1/sessions/{id}/requests` 操作任务。使用受理回执的 `runId` 操作同一 Turn。工具确认使用 `snapshot.projection.interactions` 中待处理项的 `id` 和逻辑 `turnId`。请求重试时保留原幂等键。

`stream(id, cursor)` 通过 `/events/stream` 续读。处理事件后保存游标。断线时按游标重新订阅，游标失效时重新获取快照。用 `run(id, turnId)` 确认最终状态。取消请求受理后，任务可能仍在停止过程中。

## 个人工作区与默认 Agent

用个人用户令牌和获授权的个人空间访问资源。会话与资源客户端共享同一个身份。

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

重复初始化不会覆盖已有 Agent。个人记忆库里的 `profile.md` 仅用户可编辑，最多 8192 字节，创建会话时读取。其他文档通过记忆工具按需读写。`putMemory` 新增时传版本 0，修改时传 `headVersion`。删除不会清除既有会话中已经使用的内容。

`writeFile`、`putSkill` 和 `setTools` 更新 Workspace 草稿。`setTools` 接收完整的 `tools` 和 `mcpServers`。先用 `publish` 取得版本，再用 `adoptWorkspace` 提交工作区版本和预期 Agent 版本。只有新会话使用新配置。

`bootstrap` 返回视图与可用能力。`history`、`runs` 和 `events` 分别读取消息、任务和事件。提交丢失回包时，SDK 用原请求 ID 查回执，无法确认时保留错误。用 `receipt` 再核对，避免重复提交。

### 个人设备

在个人空间用 `resources.devices()` 查询设备，将选定的 `deviceId` 放进 `managedSessions().create` 的 JSON 请求体。省略该字段时所有工具都在托管环境执行。配对后的 CLI 处理该会话中获批的 `device_read_file` 请求。推理和其他工具继续在平台执行。每次批准后，所选文件的文本都会发给平台和模型。

`resources.pairDevice(name)` 返回设备 ID 和仅在配对时返回的设备凭据。不要记录凭据。如果配对回包丢失，请先查看设备列表，撤销未使用的注册后再配对。`resources.revokeDevice(id)` 会使凭据失效并拒绝尚未完成的读取。已经提交的结果仍保留在会话里。

## 共享会话

构建客户端时用 `.apiToken(userToken)` 传入个人登录令牌并选择本人的个人空间。先设置 `definition.put("collaborative", true)`，再调用 `client.create`。用 `client.invite(sessionId, username, "contributor", expiresAt, requestId)` 邀请已有账号，有效期传 Unix 毫秒时间戳。通过 `members(sessionId)` 找到用户 ID 后，可以调用 `revoke(sessionId, userId, requestId)` 撤销访问。查看者可以阅读，协作者可以提交和补充指令，审批者可以答复原 Run 的待办。每位成员使用自己的账号和个人空间。

`connectChannel` 返回限定在当前成员和当前会话的一次性凭据，请妥善保存。用 `disconnectChannel` 撤销绑定。详见[共享会话操作](../../../cloud-agents/docs/api-reference.md#共享会话)。

## Super Agent

通过 `client.managedSessions()` 获取会话客户端。用 `taskTree(rootSessionId, rootRunId)` 定位子任务并将返回的节点传给 `respondTask`、`steerTask` 或 `cancelTask`。这些方法的第一个参数始终是主会话 ID。`inbox(options)` 用于按页查看各会话的进度和人工待办。

使用 `createTrigger`、`triggers`、`fireTrigger`、`disableTrigger` 管理个人会话自动化。重试时复用请求 ID 和外部事件 ID。字段与权限见 [API 参考](../../../cloud-agents/docs/api-reference.md)。

## 其他运行类型

以下平铺 `ServiceClient` API 仍用于其他运行类型。其 Session、command、export 协议与
原生 Managed 分开，不提供自动回退或兼容转换。

支持当前 Agent Service 的 Session/Turn 读取、keyset 列表、capabilities、快照、资源分页、
事件分页与 SSE、人工答复、steer、inject、取消、恢复、工具/Workspace 恢复回执、
生命周期回执、用量、文件、产物与 Session Webhook。文件输入前读取 capabilities。
预算修改、checkpoint 恢复、fork 仍等待服务端实现。

`exportEvents(session, turn, after, through, limit)` 流式读取一段公开事件 JSONL，
limit 为 1..1000。用快照 `as_of` 作为 through 固定历史。读到 `nextEvent()` 返回
null 后，若 `hasMore()` 为 true，以 `nextCursor()` 和原 `throughCursor()` 继续。
每个窗口用 try-with-resources 关闭；失败时从最后已应用事件游标恢复，不能提前
采用窗口的 next cursor。不完整记录和数量不符会明确报错。

快照后续页保留 `snapshot_id`，SSE 从快照 `as_of` 或最后已应用的游标继续。
命令查询会校验 Turn 归属。网络重试由调用者明确执行，并复用原幂等键及输入。
归档/删除返回受理操作，使用 `lifecycleCommand(...)` 查询应用回执。

单次请求含响应体或整条 SSE 连接都有总超时，默认 30 秒。停止消费时必须关闭流，
超时或 EOF 后从最后已应用游标重连。JSON 和上传限制为 16 MiB，错误与单个 SSE
事件为 1 MiB，缓冲下载的文件/产物为 100 MiB。大文件流式下载与完整客户端故障矩阵
另列实现/测试欠项。

真实 Agent Service/PostgreSQL fixture 的 SDK 构建步骤：

```bash
mvn -T1 -pl sdk/agent/java -am package -DskipTests
mvn -T1 -pl sdk/agent/java -am package -DskipTests dependency:build-classpath \
  -Dmdep.outputFile=target/client-classpath.txt
```

再按 `cloud-agents/tests/orchestration_runtime_team_smoke.py` 的说明，在专用本地 PostgreSQL
schema 上运行。先构建 Agent Service、Go 制品和 DSH SDK。该 fixture 使用本地配置来源及
带 fence 的假 Host，执行前停止种子控制面，不调用真实模型供应商。
