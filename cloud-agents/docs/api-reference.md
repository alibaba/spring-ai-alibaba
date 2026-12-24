# Session API

公开 Session API 直接采用 Durable 的 Run、signal、checkpoint position、事件 cursor。平台管理 API `/api/v1/**` 继续由 Go 控制面提供。所有写操作应设置稳定的 `Idempotency-Key`，未知响应使用同一请求体/同一 key 重试。JWT、API Key 和 namespace 授权在平台边界校验。

Agent Service 创建并管理会话。`{"agent":"AGENT_ID"}` 选择当前发布版本，`{"agent":{"id":"AGENT_ID","version":3}}` 指定版本。同一创建幂等键搭配不同请求内容返回 `409`。所需资源暂时无法核实时，收到 `503` 后用原键重试。创建成功获得 Session ID，另行提交请求才开始推理。

`GET /api/v1/agents/{agentId}/session-index?limit=50&offset=0` 在 `data` 中返回当前用户的会话管理摘要。该控制面索引在断连后可能延迟，实时状态以 `GET /v1/sessions/{id}` 为准。

| HTTP | Contract |
| --- | --- |
| `POST /v1/sessions` | `{ "agent":"AGENT_ID", "environmentId":"ENV_ID", "title":"...", "metadata":{} }` |
| `GET /v1/sessions?after=...&limit=100` | 加 `summary=true` 只读授权摘要 |
| `GET /v1/sessions/{id}` | 资源信息与快照，可选 `windowSize` 为 1 到 250，保留更早的未完成任务 |
| `POST /v1/sessions/{id}/requests` | `{ "operation":"submit", "payload":{ "input":"Hello" } }` |
| `GET /v1/sessions/{id}/events?cursor=...&limit=100` | `{events,cursor,highWatermark}` |
| `GET /v1/sessions/{id}/events/stream` | SSE; `Last-Event-ID` or `cursor` resumes committed events |

| operation | payload |
| --- | --- |
| `submit` | `input` (text or Durable structured content), optional `maxModelCalls` |
| `run` | `runId` |
| `snapshot`, `capabilities`, `session` | `{}` |
| `runs` | `cursor`、`limit`，返回 `{items,cursor}` |
| `history` | `cursor`、`limit`，分页读取消息与工具摘要。SDK 用 `history()` 或 `listMessages()`，事件使用 `listEvents()` 和独立游标 |
| `interactions` | `runId`; pending interaction list |
| `steer`, `inject` | `runId`, `input` |
| `convertQueuedToSteer` | `sourceRunId`, `targetRunId`, `expectedInputRevision`（来源排队 Run 的 `inputRevision`） |
| `respond` | `runId`, `interactionId` (Interaction.id), `response` (boolean confirmation or manual tool JSON) |
| `resume` | `runId`, `waitingKey`, `expectedRevision` |
| `signal` | `runId`, extension `key` (`x.*`), `value` |
| `withdraw` | `runId`, `signalId` |
| `cancel` | `runId` |
| `receipt` | `requestId` |
| `checkpoints` | 可传 `after`、`limit`。每项包含 `position` 和当前 `headPosition`，不返回内部状态 |
| `restore` | 空闲私有会话。传目标 `position` 和当前 `expectedPosition`，版本过期返回 409 |
| `fork` | 传 `position`，从空闲私有会话的检查点创建新会话 |
| `metadata` | `title`, `metadata` |
| `lifecycle` | `state`: `active`, `archived`, `deleted` |
| `file.put` | `name`, `mediaType`, `base64` (up to 8 MiB decoded) |
| `file.get`, `file.content`, `artifact.get`, `artifact.delete` | `id` |
| `files`, `artifacts` | `after`, `limit`; response `{data,nextCursor}` |
| `artifact.publish` | `fileId` |
| `placement` | 登录的会话所有者可查看当前执行位置、修订号、支持切换的工具、在线设备和阻断条件。 |
| `configurePlacement` | 在空闲的个人根会话传完整的 `tools` 映射、`harnessDevice` 或 null、`expectedPlacementRevision` 和 `confirmDevices`。仅具备交互权限的登录所有者可操作。 |
| `exportContext` | 空闲私有会话的登录所有者可选择主线程最多 32 个成功的 `turnIds`，或指定 `limit`（默认 8），可另附 `summary` 和文本 `resources`。返回预览和摘要校验值。 |
| `importContext` | 具备交互权限的登录所有者向新建私有会话提交 `context` 和 `confirmedDigest`，仅可导入一次。只带入选定文本，运行中任务和凭据保留在来源端。 |
| `budget` | `{}` |
| `budget.set` | `maxModelCalls`, `expectedRevision` |
| `usage` | optional `runId` |

`submit` 返回 `requestId` 和 `runId`，只表示已接纳；使用 `run` 读取 SUCCEEDED/FAILED/CANCELLED 等状态和结构化 output。SSE frame 的 id 是 opaque cursor，data 是 Durable Event；sequence 是十进制字符串。不能把旧 Turn 游标或原生日志 position 当作公开事件 cursor。

同一实例内可直接订阅推理预览。要跨实例接收预览或查看远程工具实时输出，在 Agent Service 和 Tool Worker 上配置相同的 `MANAGED_AGENTS_DURABLE_LIVE_EVENTS_REDIS_URI` 和频道。
在 SSE 路径加 `?deltas=MESSAGE,THINKING,TOOL_ARGUMENTS,TOOL_OUTPUT` 可选阅实时增量。
`thinking.delta` 仅在实时连接期间交付，Managed Agents 默认不在公开消息中保存 thinking。
授权到期或定时策略复查拒绝访问时，SSE 会关闭连接。
增量帧只有 event 和 data，游标只跟随有 id 的持久事件。重连后的实时订阅从当下开始。
最终消息与工具输出仍按各自的 Durable 事件契约查询。

归档拒绝新工作，删除先取消再清理 Sandbox，保留账本证据。确认审批只能回答当前待处理 interaction；已有确认回执可幂等重试。恢复要求空闲且定义版本相同；checkpoint 不撤销外部副作用。文件资源可独立管理，当前不支持在用户消息中通过 file_id 自动注入上传文件。

Agent Service 负责请求授权并向独立 Durable Runtime 提交命令。受管 Pi Worker 认领 Turn 并调用模型。客户端无需持有模型密钥。控制回执是 Durable CommandReceipt，accepted 不代表
已应用。审批由框架事务校验，不再保留平台先读后写或原始 interaction signal 接口。
queued cancel 立即终态；活动任务取消仍需核实外部操作。关闭 SSE 不取消任务，流内 resync
要求获取新快照并重连。事件 cursor 缺失表示从保留开头读，不能传空字符串。
公开用户输入与控制消息记录 requestId/inputKind，响应还记录 interactionId。

## 托管引擎

发布和更新 Agent 时省略 `harness` 和 `harnessVersion`。控制面将受管 Pi 版本写入定义摘要，显式指定其他引擎或版本会返回 HTTP 400。读取 `GET /api/v1/agents/{agentId}/definition` 可查看已发布的引擎版本。会话的 `executionResources.harness` 和 `executionResources.harnessVersion` 表示实际绑定，升级前的记录可能没有版本号。排空中的历史会话可以继续原有审批和请求重试，提交新任务或派生会话返回 HTTP 409。全局暂停准入期间，新建会话和提交新任务返回 HTTP 503。对已受理请求，使用原请求体和原幂等键重试。

## 共享会话

用个人账号在本人个人空间创建托管会话时指定 `"collaborative":true`。共享会话从空白历史开始，使用所选模型、独立提示词和 `request_review` 工具。个人指令、记忆、工作区、Skill、MCP、凭据和设备均不挂载。成员以自己的账号和个人空间访问，分享链接不授予权限。

所有者负责成员管理和取消任务。查看者 `viewer` 可以阅读完整会话。协作者 `contributor` 还可提交和补充指令。审批者 `approver` 可以查看并答复待办。多人竞争同一次审批时只接受一个决定。读取会话即可获取当前 `role`、按 Run ID 索引的 `authors` 和 `snapshot`。重新连接后应刷新 `capabilities`。

| `POST /v1/sessions/{id}/requests` 操作 | payload | 结果 |
| --- | --- | --- |
| `members` | `{}` | 返回角色和渠道绑定。仅所有者可查看全部成员和他人的绑定。 |
| `invite` | `username`、`role`、可选 `expiresAt` | 按账号名授权或替换角色，返回 `user`。 |
| `revoke` | `user` | 撤销成员和关联的渠道凭据。 |
| `connectChannel` | `channel`、`subject`、可选 `expiresAt` | 为当前账号创建绑定，安全保存仅返回一次的 `token`。 |
| `disconnectChannel` | `id` | 按绑定 ID 断开渠道。 |

过期时间使用 Unix 毫秒时间戳，默认有效期 7 天，最长 90 天。渠道有效期不超过成员有效期，更换授权会使旧绑定失效。如果未收到令牌，可列出绑定、断开旧绑定并重新创建。自建渠道须验证平台签名和发送者身份，再使用对应绑定的 Bearer 凭据。重试时用同一绑定 ID 和外部消息 ID 生成稳定的请求标识。

在本人个人空间配置的钉钉或飞书机器人私聊里，先发送 `/bind 绑定码` 配对。用 `/session 会话ID send 消息` 发起任务，用 `/session 会话ID status [任务ID]` 查询。审批命令是 `/session 会话ID approve 任务ID 审批ID`，拒绝时将 `approve` 换成 `reject`。群聊和未配对身份不能使用这些命令。

## 团队任务

在所有者的个人空间使用 `{"agent":"AGENT_ID","collaborative":true,"teamwork":true}` 创建会话。请先在所选工作区版本发布 `team.json`。共享上下文只载入声明的团队知识和角色指令。子角色默认没有业务工具，显式启用写入时只能申请调用 `team_create_issue`。普通共享会话沿用原有资源策略。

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

角色数量为 1 至 8，名称匹配 `[a-z][a-z0-9_]{0,31}`。文件上限为 32 KiB。示例展示默认限制。一次委派的数量超过并行上限时整批失败。主任务与子任务共享模型调用额度和截止时间。`reviewSeconds` 控制批准后的等待时长，`approvalSeconds` 必须大于这个值。

团队会话调用 `usage` 时指定 `runId`，统计该根 Turn 及其委派分支的模型请求次数。`teamAudit[].budget.used` 采用同一口径。已提交的回执重放不会重复计费，中断后重新发起的模型请求另占一次额度。只有平台能把子任务绑定到共享预算。

通过根会话提交请求。除 `taskTree`、`respondTask`、`steerTask` 和 `cancelTask` 外，登录用户可按权限使用以下操作。

| 操作 | payload | 权限与结果 |
| --- | --- | --- |
| `teamAudit` | `{}` | 所有者或审批人。返回审批历史、原参数、工单凭证和团队用量。 |
| `reconcileTask` | `rootRunId`、`sessionId`、`runId`、`executionId`、`revision` | 所有者或审批人。查询原操作，调用方不能指定业务结果。 |
| `reauthorizeTask` | 同上，使用当前版本 | 所有者或审批人。缺少结果时先查证，仍未找到才沿用原执行号。原发起人必须仍有权限。 |
| `retryTask` | `rootRunId`、`sessionId`、`runId` | 所有者。主任务完成汇总后按原输入重试没有业务工具的失败分支。每次失败最多产生一个重试 Turn。 |

引用中的 `sessionId` 和 `runId` 属于子任务。按根 `runId` 查询 `usage` 会计入子任务和重试。`UNKNOWN` 表示请求可能已经送达。发出 15 秒后仍查不到工单进入 `NOT_FOUND`，需人工处理。`REAUTH_REQUIRED` 表示发出前权限或批准已失效。工单保存在所有者的个人空间，凭证关联根会话和原执行号。去重保证仅适用于此工单服务。

## Super Agent、任务树与收件箱

在个人工作区发布 `subagents/<name>.md` 后创建新会话。主 Agent 可以在同一轮调用多个 `agent__<name>`，等待各自的子会话结束后汇总成功和失败结果。`start_job` 则立即返回后台任务 ID，任务结束后在原会话排入一个汇报 Turn。主 Agent 可以通过 `list_jobs`、`get_job` 查询后台任务，用户确认 `update_job` 后可以追加指令。取消父 Turn 会取消仍在等待的关联子任务，独立后台任务需单独取消。

下表中的操作通过 `POST /v1/sessions/{root}/requests` 提交。`root` 始终取主会话 ID。子任务引用包含任务树节点的 `rootRunId`、`sessionId` 和 `runId`。服务端按主会话的权限和实际父子关系校验引用。

| operation | payload | 用途 |
| --- | --- | --- |
| `taskTree` | 可选 `runId` | 按父节点 ID 和 Turn ID 还原任务树，查看结果、失败原因、人工待办及后台汇报的 `reportRunId`。 |
| `respondTask` | 子任务引用、`interactionId`、布尔值 `response` | 同意或拒绝子任务的审批。 |
| `steerTask`、`cancelTask` | 子任务引用，追加指令时传 `input` | 补充指令或取消指定子任务。 |
| `createTrigger` | `kind`、`input`，定时任务还需 `at` | `once` 指定首次执行的毫秒时间戳，`interval` 另传 `everyMs`（至少 1000），`event` 由外部应用触发。 |
| `triggers`、`disableTrigger` | `{}` 或 `{"id":"…"}` | 查看或停用触发器。 |
| `fireTrigger` | `id`、`eventId`、可选 `text` | 已认证的应用转发事件。同一触发器重试时复用事件 ID 和内容，返回同一 Turn。 |

仅个人会话的所有者登录后可以管理触发器。每个会话最多创建 100 个，包含已停用和已完成的记录。停机期间错过的周期合并执行一次。归档会停用触发器。

### 会话目录与收件箱

登录用户调用 `POST /v1/sessions/inbox`。API Key 和渠道凭据不能查询个人索引。`limit` 取 1 到 100，默认 40。保持筛选条件不变，将 `nextCursor` 作为下一页的 `after`，空页也按游标继续。列表异步更新，按当前授权过滤。并发变化可能使条目移至前页，刷新首页时按 ID 去重。

| `view` | 筛选与返回 |
| --- | --- |
| `recent` | `q` 搜索标题或会话 ID。支持 `agentId`、`sharedOnly`、`lifecycle`（active、archived、all）和 `filter`（all、unread）。返回 `sessionId`、`updatedAt` 和 `unreadCount` 等。 |
| `tasks`（默认） | `filter` 支持 all、pending、notifications、unread。可搜索标题、会话、执行者、业务单或 Run。`sessionId`、`rootRunId` 定位主任务，`taskId`、`runId`、`interactionId` 和 `reason` 定位待办，`issueId` 关联已确认的业务写入。 |

发送 `read: [通知ID]` 标记已读，审批仍然待处理。`notifications: false` 关闭提醒，后续领取时停发通知。业务待办沿用控制面 `GET /api/v1/inbox?tenant=…&namespace=…&view=action` 及其独立的 `cursor`。进入任务时平台再次核对权限。

### 渠道投递

配对后的飞书或钉钉私聊可以用 `/session 会话ID send …` 向自己的个人会话或有权限的共享会话提交任务。调度器在审批期间保留原 Run，结束后只发送状态摘要和查询命令。配置 HTTPS 公网地址后附上需要鉴权的链接。投递记录随 Run 保存，断线重试独立于任务执行。

下列操作通过 `POST /v1/sessions/{id}/requests` 调用。

| 操作 | 参数 | 访问与行为 |
| --- | --- | --- |
| `deliveries` | 可选 `after` | 所有者或原发起人。每页最多 50 条可见记录。 |
| `claimDelivery` | `runId` | 仅原渠道。只有本次成功领取才返回 `lease`、`summary` 和 `link`。使用 `id` 作为渠道去重键。 |
| `ackDelivery` | `runId`、`lease` 及 `receipt`、`failed: true`、`uncertain: true` 三者之一 | 回执响应丢失时原样重试。确认失败时退避，连续六次失败后停止自动重试。结果不明时先核实。 |
| `retryDelivery` | `id`、`runId`、`attempts` | 仅所有者。核实渠道未收到消息后释放 FAILED 或 UNCERTAIN，沿用原 Run。 |

租约为 45 秒。WAITING 和 RETRY 可继续轮询，遵守 `nextAttempt`。DELIVERED 和 SUPPRESSED 结束投递。外部渠道缺少去重能力时无法承诺消息只展示一次，钉钉发送结果不明确时转人工核对。
