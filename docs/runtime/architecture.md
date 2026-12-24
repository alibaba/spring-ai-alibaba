# 通用 Durable Runtime 与 Managed Agents 架构

Durable Runtime 让一次已受理的请求可以跨进程、跨设备、跨等待周期继续执行。客户端拿到 Turn 的标识后可以离开。接管任务的执行实例从最近一次提交的模型输入、工具结果和应用状态恢复，沿用原会话、权限边界和调用标识。Runtime 管执行进度，Harness 决定下一步做什么，业务平台决定谁可以做、可以使用哪些资源。

自建应用通过[框架集成或 CLI](agents.md)接入 `agentrt.v1`，自主选择 Worker 类型。Cloud Agents 固定运行 Pi，同一组 Pi Worker 可以服务多个 Agent。Managed Agents 的所有会话经 Agent Service 校验用户身份，再以平台签名委托 Runtime 执行。客户端只持有平台访问凭据。Agent Worker 和 Tool Worker 分别使用自己的身份认领工作。

## 组件与部署边界

![本地、自建和托管部署](../assets/architecture-zh.svg)

自建部署由应用指定 Harness 和执行环境。托管部署将资源发布和会话访问分开，使用同一套 Runtime 执行协议。

![托管服务的路由和执行边界](../assets/cloud-zh.svg)

| 边界 | 权威数据与职责 | 独立扩缩容依据 |
| --- | --- | --- |
| Gateway、Control Plane | 路由、租户与空间、Agent 发布版本、成员、模型连接、Skill、MCP、记忆库、设备、凭据和策略 | 管理请求、资源量和变更积压 |
| Agent Service | 平台会话目录、访问校验、冻结的资源绑定、执行授权、协议投影、回调与通知 | 活跃会话、长连接、待交付回调 |
| Durable Session | Session 与 Thread、成员权限、请求回执、消息历史、快照和事件续读 | 在线连接、历史查询与事件订阅 |
| Durable Execution | Turn 队列、租约、模型步骤、工具调用、等待与唤醒、检查点和执行用量 | 认领延迟、执行提交速率与到期任务积压 |
| Agent Worker 与 Adapter | 还原原生消息和应用状态，准备模型请求，运行 AgentLoop，把决策和工具结果提交给 Runtime | 模型并发、Harness 名称和状态格式。兼容的实例才可接管 |
| 工具执行端 | 进程内函数、外部 API、平台回调、独立 Hands 各自持有访问其环境所需的最小权限 | 工具耗时、网络边界、设备在线状态与隔离要求 |

Runtime 可与应用就近部署，也可作为多个应用的共享服务。共享服务使用 PostgreSQL，单机验证可用 SQLite。RocketMQ 分发平台授权、配置与会话摘要，也在独立的 Topic 上传递云端执行通知和工具结果。Agent Worker 和 Tool Worker 独立向 Runtime 认领任务，运行状态与认领资格以执行库为准。

## Durable Session 与 Durable Execution

![会话与执行的存储和调用关系](../assets/runtime-zh.svg)

**Durable Session** 回答用户在这段会话中做了什么、现在进展如何。Managed Agents 决定租户、资源和产品访问策略，Runtime 按委托身份和会话角色校验操作。Session 受理请求、校验重复提交，再调用 Execution 的命令接口。观察会话时可按需读取三类数据。

| 读取方式 | 用途 | 保留边界 |
| --- | --- | --- |
| `history` | 分页读用户输入、助手回复和工具摘要 | 单独保存消息，清理事件后仍可查历史 |
| `snapshot` | 打开会话时取得当前进度和订阅起点 | 展示当前状态，隐藏 Worker 租约和 Harness 私有数据 |
| `events` | 从游标追踪后续提交 | 与消息分页使用不同游标。事件超出保留窗口时重新读取快照 |

**Durable Execution** 决定同一 Turn 何时继续、由哪个实例继续、哪些结果可以复用。运行中的任务靠执行日志、等待条件和租约自动恢复。任务结束后，Runtime 为主线程或独立分支保存稳定的 Harness 状态、私有应用状态与可公开的业务进度。客户端可查询检查点的位置、时间和关联 Turn。只有执行端接管时才需要还原内部状态。

**两个模块共用一次事务。** 例如，Worker 提交最终答复时，Execution 推进任务、记录检查点，Runtime 在同一事务内写入消息、事件和回执。写入失败会一起回滚，提交成功后才通知订阅者。Worker 无需回调在线的会话服务。默认 `AGENTRT_MODE=all` 使用一个进程。按流量拆成 `session` 和 `worker` 两组实例时，两组仍加载同一套核心逻辑、连接同一 PostgreSQL 库。会话入口离线期间，已受理的任务仍能推进，客户端重连后可补读。

**显式恢复与分支。** 可从空闲源线程的检查点创建独立分支，分支继承当时的状态并开始自己的消息历史。要恢复原线程，会话须空闲、定义须匹配，并传入当前 `headPosition` 作为 `expectedPosition`。恢复追加一个新版本，原消息与已发生的外部操作都保留。并发恢复时，先提交的请求会改变版本，其他客户端须重新读取后再决定是否继续。已有公开进度时，旧格式中未记录这部分数据的检查点会标记为 `missing_public_state`。

## 一次请求如何继续

受管 Pi 和 Hands 分别通过 `worker/presence` 和 `execution/presence` 登记实例。Runtime 根据心跳、排空标记、版本、路由和可用槽位决定是否准许新认领。正在执行的任务继续按原租约提交。控制指令有独立的接收确认。长工具完成后由 Hands 从执行存储推送结果，回执超时按原执行号查证。详见[派发与恢复](../../cloud-agents/docs/cloud-rocketmq.md)和[运行观测](../zh/cloud/operations.md)。

1. **创建会话。** 平台解析身份、发布版本和资源权限，持久化会话的执行引擎、Harness 和工具路由。Runtime 按租户与 Session 创建主 Thread，校验定义指纹。重试相同创建可安全返回，改变已绑定的定义需要显式升级。自建应用也可以按预注册的 Agent 标识创建。
2. **受理请求。** Agent Service 先验证调用者权限，再转交请求号与输入。Runtime 把 Turn、回执和已提交事件写入同一事务。客户端可凭请求号查回原回执。平台的 `runId` 对应 Runtime 的 `turnId`。主 Thread 串行，独立 Thread 可并行。
3. **恢复模型步骤。** Worker 主动认领符合其租户、Harness、状态版本和模型连接的任务，拿到租约和递增的 epoch。适配器先准备输入并提交检查点，随后调用模型。完整决策提交后才可派生工具调用。失败时复用已记录输入并消耗重试预算，旧实例的迟到写入由租约和版本校验拒绝。
4. **执行工具。** 每次调用有独立 executionId。必须审批时先保存等待条件。进程内工具按可重试性处理，外部任务按原标识查询，回调或 Hands 可以在原 Worker 离线后交回结果。只有明确可安全重试的操作才重发，无法查证的副作用保留给人工处理。工具执行环境按原绑定接续，工作区文件另需持久存储。
5. **等待与继续。** 工具、人工输入、子任务或授权未就绪时释放计算资源。条件满足后继续同一 Turn，适配器按原调用标识把结果交还原生消息序列。模型已经确认的结果直接复用。进程内线程、网络连接和调用栈无需恢复。
6. **对外观察。** 快照与后续事件共用游标。客户端可以从断点续读，在原 Turn 上追加指令、取消或审批。已提交的事件供重放和下游投影使用。生成中的预览允许丢失。平台的外部通道、通知和跨会话待办最终应按事件标识幂等消费。

## Harness 适配边界

接入新框架时先确认能看到哪些步骤。平台可以用同一套 Session API，实际可恢复的最小单元由适配器的提交点决定。

| 接入方式 | 适配器需要做什么 | 中断后能恢复到哪里 |
| --- | --- | --- |
| 原生控制模型步骤 | Spring AI、TypeScript 或 AgentScope 适配器需要持有单步模型调用，保存可还原的原生消息、模型参数和结果关联，避免框架在记录意图之前自行执行工具 | 已提交的决策和工具结果可复用，丢失的模型尝试按预算重试。自定义中间件也需持久化影响决策的状态 |
| Pi Coding Agent | 原生 AgentSession 负责展开输入。适配器先固定模型输入，再调用 Pi 的流式模型接口，提交决策后才执行工具。并行结果按调用 ID 回填 | 从检查点恢复项目 Markdown、展开后的用户输入、Pi 原生模型回复与工具结果。已批准的副作用仍受执行记录约束 |
| Codex App Server | Rust 进程注册动态工具。每次模型尝试独享临时目录与本机 Responses 入口。工具 RPC 返回内部占位符，入口在下一次推理前截住请求并核对整批调用，随后中断本轮原生推理 | 同一笔决策提交原生 Thread ID、压缩 rollout 和工具意图。全部结果就绪后仅替换对应调用的占位符，在隔离目录中通过 `thread/resume` 恢复同一 Thread。若要求裁掉历史，按保留的消息启动新 Thread |
| 只开放工具扩展 | 通过 Pi 扩展或自定义工具发起受管任务，宿主记录外层调用与受管任务的对应关系 | 能查回委派任务和结果。外层宿主需要自行恢复原对话和未提交的推理 |
| 只开放 MCP 或远程接口 | 由 MCP 服务、SDK 或 Connector 将请求号、远端作业标识和查询结果关联起来 | 能跟踪独立任务。若远端没有幂等写入和查询接口，回执丢失时只能暂停查证 |

模型、上下文检索代理和远程工具代理可分别启用。代理能统一访问边界并捕获输入输出，无法单独还原 Harness 私有状态。托管和本地推理的区别在于谁启动兼容的 Worker。设备只承担工具执行时无需本地模型和推理内核。

### 本地执行与故障边界

每个 Worker 按租约推进当前 Turn。Codex 的本地入口每次只向上游转发一次推理，后续请求只用来确认批次边界。工具占位符不会作为执行成功的证据传给上游。执行记录按调用标识和结果标识匹配，即使多个工具同名、乱序完成，恢复时也不会把结果交给错误的调用。过期 Worker 的临时文件不能推进新实例持有的检查点。单个 rollout 解压上限为 16 MiB，提交仍需满足 Runtime 的 4 MiB 请求限制。

工具所在设备与推理实例可以独立选择。本地工作区工具使用执行 Worker 的文件系统，工作区绑定不会复制文件。审批前不执行写入。执行结果不明时由 Runtime 保留待核实状态，避免将丢失回执误判为执行失败。跨设备或隔离环境中的工具仍使用 Hands 或外部服务。

### 云端会话如何借用个人设备

会话始终由 Cloud Agents 管理。用户在空闲边界确认执行位置，Runtime 为后续任务记录这次选择。设备经 Gateway 和 Agent Service 校验设备身份、会话和归属。用户可以只把获准的文件工具放在设备上，也可以用自己的模型服务执行兼容的 Pi 推理步骤。

- **模型步骤。** 云端准备上下文并校验检查点。设备仅接收允许携带的指令、历史文本、工具描述和已授权的工具结果。设备返回决策，云端校验调用并重建新的助手消息。设备无法替换历史消息、提交工具回执作为模型结果或修改权限。私有检索、未授权工具历史及不兼容的状态会阻止下发。
- **长上下文。** Pi 默认在序列化历史超过 256 KiB 且存在完整边界时，用独立的模型步骤压缩旧对话。摘要、覆盖范围与原文摘要值一同保存。工具调用与结果成组保留。显式设置 `historyTurns` 时使用指定的历史策略。压缩留在云端，普通推理的位置可单独选择。
- **文件操作。** 设备按绑定目录执行，结果返回原任务。等待中的写入仍由原目标查证。切换模型或工具位置不会同步工作区，也不会迁移会话。

### 应该保存哪些状态

- **Session 与 Thread** 固定发布版本、Harness 状态格式、Skill 清单和工作区标识。工作区绑定只说明去哪里找执行环境，文件快照与环境恢复由对应的存储和 Sandbox 服务承担。
- **Turn** 保存请求号、发起人、任务授权、过期时间、用量上限和必要的业务关联标识。恢复时重新校验当前权限，禁止把原 HTTP 请求、用户令牌或进程内对象整体序列化。
- **模型步骤** 保存实际送入推理的消息、检索片段或可验证的不可变引用，以及准备完成的检查点。重试同一步使用原输入，开始新一步才重新检索。无法读取原输入时等待依赖恢复，避免无提示替换。
- **工具调用** 保存模型调用标识、执行标识、参数、审批、目标绑定、远端句柄、结果与查证证据。同名同参的并行调用分别入账。恢复时先读取已提交结果，再查询在途任务，最后才考虑重新执行。
- **应用状态** 由应用声明可持久化的数据结构及版本。与 Agent 决策同步变化的状态随步骤提交，外部业务系统仍保存自己的事实数据。跨库操作使用业务幂等键、回执和对账，不能把一次成功的本地提交解释为外部副作用只发生一次。

## 资源绑定与工具执行

**模型连接和生成参数分别固定。** Agent Service 根据已发布的 Agent 生成执行定义。`modelRoute` 标识模型连接，`modelConfigVersion` 标识会话使用的模型配置。Runtime 按 Worker 凭据中的路由范围分配任务，续租、提交时再次校验。Worker 从自己的部署环境取得模型密钥。修改模型连接后，应保留旧连接的 Worker，直到依赖该连接的会话结束。路由摘要没有验证 Worker 实际访问的服务地址，部署方要保证凭据和端点匹配。

**发布内容随会话保存。** 平台保存发布时的工作区文本。执行定义和会话的 `executionResources` 携带版本及内容摘要。每个 Skill 的摘要覆盖其目录下获准读取的文件。Agent 按需调用 `read_resource`，由 Agent Service 在冻结版本中取回原文，工具结果进入该 Turn。未启用的 Skill、隐藏路径和目录跳转不可读。该接口只读，Sandbox 内生成的文件需要另行持久化。

**工具启动和结果查证分开处理。** 审批通过后，Tool Worker 按 `executionId` 认领工作。它先查共享执行记录，未受理的调用才交给本地执行服务。真正启动前，Agent Service 复核发布时的工具绑定和当前执行授权，再向 Runtime 核对会话、Turn、调用标识、目标及参数。执行中的工具可以独立运行，Agent Worker 无需占用推理资源。Tool Worker 发送结果后即使回执丢失，替换实例也能查回同一条记录。已有句柄却查不到原记录时，结果进入 `unknown`，需要核对外部状态。平台生成的 `tool_batch` 暂未暴露给远程 Harness，每个具体工具分别审批和记录。

## 平台接入契约

平台实现位于 `cloud-agents/agent-service`。`platform/RemoteSessions` 处理绑定、授权和记忆回调，`execution/remote/RuntimeClient` 负责签名及传输，`RuntimeProjection` 把通用状态转换为现有会话 API 的结果。无平台依赖的 TypeScript 内核只认识定义、授权、命令与执行结果。

| 调用 | 约束与异常处理 |
| --- | --- |
| `session/create`、`grant` | 平台委托绑定租户、主体、会话、POST 路径、有效期和请求体摘要。新建后默认禁止执行，授权代次单调递增，旧消息不能恢复已撤销的授权 |
| `session/submit`、`receipt`、`control` | 使用稳定的 requestId，重复请求须保持内容一致。超时先查回执，拒绝把请求转投另一个引擎。控制操作仍需平台授权 |
| `worker/claim`、`renew`、`commit` | 认领和写入使用同一任务身份、epoch 和提交编号。模型重试消耗本次任务的模型调用额度。Worker 通过独立凭据连接 |
| `execution/claim`、`session/authorizeTool`、`execution/observe` | Hands 身份绑定租户和目标。Agent Service 用平台签名确认当前调用允许启动。结果按执行标识与认领轮次写回，过期轮次不能覆盖新结果 |
| `execution/complete` | 可选的外部作业回传接口。按租户、目标、回传主体和已确认的作业句柄核对，轮询与主动回传共享同一个结果和回执 |
| `session/pending` 与回调 | 按活动会话调度核对。回调只携带待处理调用，平台验证记忆库挂载，先查执行记录，未找到才按同一执行标识发起。回执丢失后再次查询 |
| `session/snapshot`、`events`、`turn`、`usage` | 对外仍由 Agent Service 执行访问校验并转换状态。已提交事件按游标分页，SSE 可另行订阅短时文本预览 |

用户访问授权、平台请求签名、任务执行授权和 Worker 租约的生命周期相互独立。用户退出不会终止后台任务。控制面不可用期间，已有授权在有效期内继续生效。执行授权过期时暂停新的执行，更新后重新排队。明确撤销按中断处理，旧租约不能继续写入。访问校验失效时拒绝用户请求。需要控制面查询的记忆操作等待原服务恢复。已经发出的外部副作用不能靠撤权撤销，恢复时仍需核对。平台签名密钥、模型密钥与 Worker 凭据必须分开管理。

## 平台如何组织一次执行

1. **受理。** `ManagedSessions` 校验会话和当前用户。`RemoteSessions` 按会话与请求号确定 Turn ID，先保存发起人、调用上限和请求摘要，再向 Runtime 提交。平台的 `runId` 对应这个 Turn，Worker 更换不会改变它。
2. **查证。** Runtime 保存提交回执。提交超时后，Agent Service 用相同的请求号查询回执。客户端重试时使用原请求号和原输入。复用请求号修改内容会收到冲突。
3. **执行。** Agent Worker 按模型连接、Harness 和状态版本认领。用户可在私有会话中把尚未认领的排队输入转为当前 Turn 的补充指令。Runtime 在一个事务中核验输入版本、撤销排队任务并保存指令。
4. **协作。** 共享会话在平台侧校验当前成员及角色。子 Agent 使用独立会话执行。父任务保留等待条件，审批请求可以从父任务树送达子任务，结果再交回原调用。会话查询、待办和交付读取同一份执行状态。
5. **恢复。** Runtime 暂时失联时，依赖执行数据的操作返回不可用。Agent Worker 停机时，已受理的任务保留在队列中。平台记忆等外部依赖中断时，按执行标识等待和查证，接管者复用已提交结果。

## 部署与能力边界

- [本地平台](../../cloud-agents/deploy/README.md) 包含 Gateway、Control Plane、Agent Service、Runtime、Agent Worker 和 Tool Worker。生产部署可分别扩容。Runtime 的不同入口必须指向同一逻辑执行库。
- Agent Service 仍复用 AgentScope 的平台存储、数据类型和工具契约。Tool Worker 复用工具执行记录。AgentLoop 只在 Agent Worker 中运行。
- 平台私有会话支持从已保存的检查点新建会话或恢复当前会话。共享会话不开放这两项写操作。平台 SSE 始终提供已提交事件。添加 `deltas=MESSAGE` 可接收模型文本增量。预览不写入历史，也不会推进事件游标。平台的合成工具 `tool_batch` 尚未开放给远程 Harness。
- 运维重点包括最老待领任务、授权到期、待查证的执行、回调积压和会话索引延迟。任务挂起时先确认依赖和原回执，避免重复执行外部操作。

## 按任务选择执行方式

会话和执行共用一份持久记录。Session 提供输入、查询、协作和控制接口。Execution 负责认领、提交和恢复。两类入口可以在同一服务内运行，也可以分别部署并共享 PostgreSQL。各 Harness 的接管范围见[适配说明](compatibility.md)。

| 应用需要 | 配置或接口 | 恢复边界 |
| --- | --- | --- |
| 普通对话 | 同一 Thread 上提交请求 | 按序执行。不同 Thread 可以并行 |
| 参与当前任务 | 在定义的 `handlers` 中选择 `join` | 每位参与者有独立消息与处理进度，所有参与者完成后主任务才结束。并发修改公开状态需要校验版本 |
| 独立推理池 | 定义设置 `modelExecution` 为 `worker`，另配 `workerRole` 为 `model` 的匹配身份 | Agent 准备输入后释放租约。模型实例提交响应，再由可用 Agent 应用。没有匹配实例时保持排队 |
| 可恢复的多阶段工具 | Hands 工具设置 `staged` 并调用 `stage` | 已完成阶段返回保存的结果。结果未知时用原操作 ID 查证，缺少依据时等待核对 |
| 长期子任务 | 绑定委派工具，按需启用 `persistentDelegate` | `agentKey` 选择可复用的子 Thread。默认传播取消，只有 `allowDetached` 和调用的 `detached` 同时启用才允许独立运行 |
| 受限代码编排 | TypeScript Adapter 的 `codeMode(source, allow, maxCalls)` | 先校验整段代码，仅处理受限表达式、顺序工具调用和返回值。每次调用分别授权并保存回执。默认 16 次，上限 64 次 |

### 可靠消费与实时查看

[多副本订阅与长会话恢复](../zh/runtime/subscriptions.md)介绍事件页合并、慢连接处理和历史游标。客户端示例见[订阅指南](../zh/sdk/events.md)。

`session/consume` 按租户、会话、主体、Thread 范围和消费方名称保存进度。先把事件应用到自己的索引，再用返回的 `previous` 和 `cursor` 调用 `session/ack`。写索引后崩溃可能再次读到同一页，索引按事件身份去重。游标早于保留窗口时，从同一范围读取新快照，重建索引后再用 `reset` 确认新位置。实时预览只用于界面展示。

`session/runs` 按状态和 Thread 过滤，`session/jobs` 按父任务或 Job 查询。历史消息可以通过 `direction=backward` 反向读取。改变过滤条件或读取方向后必须从新的一页开始。`snapshot` 包含各 Thread 的公开状态和版本。请求 `includeMessages` 会同时读取会话消息，长会话列表和历史查询应当直接使用分页接口。

### 路由与运维

![RocketMQ 派发与认领](../assets/dispatch-zh.svg)

[执行通知与 Worker 认领](../zh/runtime/dispatch.md)对照进程内通知、HTTP 长轮询和 RocketMQ 的适用边界。

执行池按租户、队列、角色、Harness、状态版本、模型连接和能力选择任务。云端 Pi Worker 有空闲槽位才从普通 Topic 接收 Turn。同一实例还通过 LiteTopic 接收定向控制信号，收到后向 Runtime 复核租约和控制状态。Hands 订阅工具命令与取消，结果按工具执行 ID 发回，Runtime 直接消费并保存回执。接续该 Turn 的 Pi 可以是另一实例。

Runtime 在保存任务状态的事务中更新派发记录。执行副本内置的派发循环领取到期记录，在事务外发往 RocketMQ。多个副本通过行锁跳过其他副本已领取的记录，故障后可重新领取到期记录。每次重新安排执行都会生成新的 `dispatchId`。发布成功后如果 Worker 没有认领，Runtime 保留重发机会。认领成功后，下一次检查推迟至租约到期。收到重复或过期消息时，Worker 无法据此领取其他任务。工具结果不确定时仍需查询执行记录或核验外部效果。

外部 Worker 可以只用 HTTP 长轮询。App Server 内嵌 Worker 通过进程内提交通知和到期计时器唤醒，直接调用相同的执行接口。三条路径均遵守会话授权、线程排队和租约校验。

`admin/drain` 停止给指定主体分配新工作，已有工作可以续租并提交。`admin/overview` 提供等待、重试、积压和用量信息。`admin/compact` 先校验恢复基线，再删除早于基线的增量。使用文件式 `AGENTRT_CONFIG` 时，替换文件并向每个进程发送 `SIGHUP` 可重新加载身份配置。校验失败时保留原凭据，环境变量设置的签名密钥优先。

## 操作、接管与计量

一次用户请求对应一个稳定的 `turnId`。每次 Worker 认领都得到新的 `runId` 和租约代次。一次模型决策与它发起的多次工具调用共享 `stepId`。每次调用有独立的 `operationId`，即使参数相同也各自记账。外部工具沿用 `executionId` 作为业务幂等键，查询和重试使用新的 `attemptId`。

Worker 通过 `prepare` 提交模型输入、Harness 检查点和应用状态。Java 与 TypeScript 宿主先提交 `response`，再以 `decision` 应用已保存的结果。接管时如果已进入 `decide`，Runtime 直接读回响应。只有部分流式预览时，需要按预算重新推理。工具已经执行但回执丢失时，优先查证原操作。不能确认的副作用保留为 `unknown`，取消也会等待查证。`apply` 按模型发起顺序校验整批结果 ID。

恢复读取带定义指纹的最近基线和后续增量，校验版本、位置和摘要。损坏的记录会使任务进入 `interrupted`，原因为 `journal_incompatible`。保存的信号和外部回执独立于 Harness 检查点，恢复时不会回退。`maxLostRuns` 控制无进展连续接管次数，默认允许 3 次。超限后未进入外部执行的任务失败并放行后续请求，结果未确认的本地操作保留待查证状态。

`session/graph` 提供调用关系、每次尝试、结果应用时间和剩余预算。`session/usage` 可按 Thread、Turn 或 Runtime Run 过滤。平台对外的 `runId` 对应 Runtime Turn，包含该任务历次接管的用量。`maxModelCalls` 限制已分配的模型尝试，`maxTokensPerTurn` 限制已知用量达到阈值后发起下一次请求。单次响应可能超过剩余额度，供应商未返回的用量会记入 `unmeteredAttempts`。定义可配置 `prices.inputMicrosPerMillion` 与 `prices.outputMicrosPerMillion`，均以每百万 Token 的百万分之一货币单位计价。费用缺失时用 `unpricedAttempts` 区分未知与免费。

## 外部作业主动回传

长程工具可以先返回 `running` 和稳定的 `handle`。Runtime 保存句柄和下次查询时间，Agent 和工具执行器都可以释放租约。作业完成后，已授权的服务直接把结果提交给执行入口。若未收到回调，仍由 Connector 或 Hands 根据原执行号查证。

1. 发布 `connector` 或 `hands` 绑定时填入 `completionSubject`，例如 `report-service`。为外部服务单独配置 `kind: "completion"` 的凭据，`subject` 与该字段相同，`target` 与工具目标一致，且属于同一租户。该凭据只能提交作业终态。省略 `completionSubject` 关闭回传。
2. 工具服务保存 Runtime 的 `executionId`、`sessionId` 与自己的 `handle`。启用回传的 HTTP Connector 在首次提交时携带会话号和执行号。服务返回 `running`、`executionId`、`handle` 和可选的 `retryAfter`（毫秒）。Hands 接到作业后也可通过 `execution/observe` 登记句柄。
3. 在执行入口调用 `POST /v1/execution/complete`。Java 和 TypeScript 客户端都需使用外部服务的专用令牌。`status` 允许 `succeeded`、`failed` 或 `canceled`。首次发送前生成并持久保存 `receiptId`，超时用原数据重试。

```ts
const result = await providerClient.completeTool({
  sessionId, executionId, handle, receiptId,
  status: "succeeded", result: { reportId },
});
```

```java
var result = providerClient.completeTool(sessionId, executionId, handle,
        receiptId, "succeeded", Wire.object().put("reportId", reportId));
```

确认回传的响应含 `resultId`。回传先于句柄登记会收到冲突，需等句柄确认后再重试。句柄不一致、同一回执号携带不同数据，或已确认的结果与本次回传冲突时需要查证。若轮询已得出相同终态和结果，接口返回已有结果号。任务取消期间收到成功回执会保留副作用事实，原任务继续按取消处理。已登记的分阶段工具必须先确认所有阶段，才可提交成功。

### 远程工具的等待与重试

查询已有作业与重新启动工具使用不同条件。执行器提交 `execution/renew` 时可设置 `admit: true`，在启动前获取 `admission`。`allowed` 允许在当前租约内按原执行号继续，`deferred` 需等待授权恢复或任务继续，`denied` 必须停止发起新的外部操作。即使获得许可，直接重发外部请求仍需要工具支持幂等并先按原执行号查询。已确认的句柄只能继续查询或取消。

执行器暂时无法确认供应方状态时提交 `unavailable`。前四次连续失败后按 250、500、1000、2000 毫秒退避，第五次进入 `unknown` 并等待查证。成功取得 `running` 进度会清零连续失败计数。提供方明确无法查证的情况可直接报告 `unknown`。运行时收到取消请求后，旧执行器续租或报告的轮询间隔不会推迟取消。
