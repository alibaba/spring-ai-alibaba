# Managed Agents 与独立 Durable Runtime

## 运行架构

所有会话都由独立 Runtime 调度。客户端使用平台 API，Agent Service 负责平台授权和会话目录。Agent Worker 运行受管 Pi，可独立于会话服务扩缩容。每个副本都从冻结版本恢复当前任务的模型路由、工具权限和工作区，审批与工具执行仍由平台管控。

```mermaid
flowchart LR
  Clients --> Gateway
  Gateway -->|Management| CP[Control Plane]
  Gateway -->|Sessions · SSE| AS[Agent Service]
  CP -.->|RocketMQ| AS
  AS -->|agentrt.v1| RT[Durable Runtime]
  AW[Pi Worker × N] -->|Claim · commit| RT
  AW --> Model
  TW[Tool Worker] -->|Claim · result| RT
  TW -->|Authorize| AS
  TW --> Tools[Sandbox · MCP]
  RT --> DB[(Execution store)]
```

`platform/RemoteSessions` 实现 `AgentExecution` 和 `TurnAdmissions`。`execution/remote` 负责签名请求和协议转换。平台 API 的 `runId` 对应 Runtime 的 Turn，同一 Turn 可以由不同的 Worker 接管。详见[架构与执行契约](../../docs/runtime/architecture.md)。

## Session 由谁管理

**发布 Agent 时**，控制面在同一事务内保存版本和变更通知。Agent Service 收到签名的版本标识后，通过内网读取资源定义，在首个会话创建前解析模型、工作区文件、工具目录、默认挂载和授权。共享存储加密保存执行配置，权限独立更新。个人所有者的私有会话、共享会话和团队协作分别准备配置，团队协作需要有效的 `team.json`。发布或修改个人偏好后，控制面还会立即通知 Agent Service 版本已变化，缩短其他客户端读到旧版本的时间。

**创建 Session 时**，Agent Service 生成会话 ID，绑定调用方、Agent 版本和资源，保存幂等记录。即使期间发布了新版，使用同一请求和幂等键重试仍返回原会话。创建会话不会触发推理。用户提交输入后才生成 Turn，由 Runtime 持久化排队，Agent Worker 认领后执行。已有会话固定执行配置，权限变更独立生效。

**管理 Session 时**，修改标题、分支、归档、恢复、删除、查询和订阅事件都由 Agent Service 处理。触发器、AgentTask 和 Endpoint 可以通过私有接口提供关联 ID 和冻结的资源契约，由 Agent Service 保存绑定并处理重试。升级前登记的契约仍可读取。Go Team 和 Workflow 继续使用各自的编排接口。

**管理视图**使用最终一致的只读索引。Agent Service 在会话变更的同一事务中写入带序号的摘要，再经 RocketMQ 投递。控制面忽略重复或过期的更新。摘要只包含标识、标题、生命周期和时间信息，不包含对话正文、工具输出或凭据。实时查询、授权和执行均以 Agent Service 的状态为准。

## 控制面不可用时的会话行为

**用户访问。** Agent Service 在本地校验登录凭证、会话权限及成员身份。已登录的用户可以查看已有会话、用游标续订 SSE、提交新 Turn、审批或取消。登录失效后，该登录凭证无法继续操作会话。CLI 和 ACP 只缓存租户与命名空间等路由信息，服务端仍独立授权。

**任务执行。** 平台随请求保存发起人和执行授权。退出登录不会取消已受理的工作。Runtime 在认领和提交时检查执行许可。Agent Service 定期核对活跃 Turn 的成员权限，并在工具启动前复核。撤权按异步变更生效。外部已发生的操作需要查证。

控制面在资源变更的同一事务中写出站记录，经 RocketMQ 下发登录状态、账号变更、权限快照和 Agent 发布版本。Agent Service 校验签名并将最新记录保存到共享存储后再确认消息。`latestAgentVersion` 提示已收到的发布版本，已有会话继续使用接纳时冻结的配置。权限变更为异步传播，消息到达前存在短暂延迟。

用户访问快照有效期为 1 小时，执行授权依据最近一次策略签发时间可持续 24 小时。登录、API Key、成员授权及任务自身期限可能更早到期。控制面正常时每 30 分钟续发权限。控制面无法核实缺失或过期的访问权限时，新操作返回 503，明确拒绝仍按拒绝处理。

**离线新建会话。** 只要登录凭证和资源授权有效，所有者就能在已准备好的版本上创建首个会话或继续开新会话。收到版本号后还需要完成配置准备。未下发的版本、应用凭证、显式指定的环境、设备或挂载等可能需要在线解析。控制面不可用时，这类请求返回 `503`，恢复后用原幂等键重试。已明确拒绝的请求仍然拒绝。

**等待控制面。** 登录、管理资源和首次打开控制台依赖控制面。已运行的任务遇到共享记忆读写、设备操作或需向 Vault 获取凭据的工具时，在对应的执行点等待。共享记忆通过原执行 ID 先查询回执，只有确认没有执行记录才重发幂等请求。Worker 在记录首次 MCP 派发前解析凭据。控制面恢复后由后台工作线程自动继续。对于已经发出、无法查证结果且不支持幂等的外部操作，不会盲目重发。

## 执行与恢复

- Agent Service 在提交前记录请求号和发起人，Runtime 持久化输入及回执。连接中断后先查原请求号，再决定是否用相同请求重试。
- 兼容的 Agent Worker 认领 Turn，按冻结的模型路由和工作区版本恢复执行。审批和长时间工具等待可释放 Worker。任务树中的子 Agent 使用独立会话，结果由平台回调交回父任务。
- Tool Worker 按执行 ID 查询工具记录。已完成的结果可以复用，结果未知且可能产生副作用的调用需要查证。用户通过 SSE 游标继续读取已提交的事件。
- Runtime 停机期间无法受理新任务。仅 Agent Worker 停机时，Runtime 仍可受理请求，排队的 Turn 在 Worker 恢复后开始执行。

## 支持边界

本地部署使用 Spring AI Agent Worker 和 OpenAI Chat Completions。也可部署使用 AgentScope Adapter 的独立 Worker。已接入文本任务、排队与控制、共享会话、子任务审批、版本化 Skill 和工作区、记忆、MCP 与 Sandbox。私有会话空闲后，可从已保存的检查点新建会话，或带当前版本恢复原会话。操作会保留旧消息和外部副作用。实时增量预览与合成批量工具暂未接入。

Durable Session 维护成员、消息历史、快照和事件流。Durable Execution 调度 Turn，处理认领、工具等待和中断恢复。二者在同一事务中提交执行进度和用户可见的消息。按入口分开部署时，已受理的工作不依赖会话入口在线。可在会话入口恢复后读取快照并续订事件。

## 开发与验证

在仓库根目录按照[部署指南](../deploy/README.md)初始化并构建镜像。`tools/runtime/test-managed.sh` 验证两个 JVM Harness。`node tests/runtime/managed-gateway.mjs` 使用隔离的 Compose 项目测试 Gateway、会话授权、共享任务和故障恢复，结束后清理该项目。
