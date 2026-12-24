# 0.1.0 接入范围与恢复边界

参见[集成指南](agents.md)。以下列出自建 Runtime 的适配范围。Cloud Agents 固定采用 Pi，个人设备可在授权范围内处理指定会话的模型或文件工具步骤。

## 执行协议

`agentrt.v1` 用 JSON 传输，可从 [OpenAPI](../../runtime/protocol/openapi.json) 和 [JSON Schema](../../runtime/protocol/schema.json) 查看接口。在发行包中两份契约位于根目录。Session 内的主 Thread 默认排队，独立 Thread 允许并行。控制和提交共享 Thread 中的请求号，重复提交必须保留主体、目标和载荷。服务端按提交记录生成可回放事件。SSE 预览允许丢弃。

| 组件 | 实现与验证范围 | 使用边界 |
| --- | --- | --- |
| Spring AI 2.1.0 | 独立 JVM 使用原生 ChatModel、ToolCallback、ToolResponseMessage 接收和恢复。同步与流式路径均覆盖。测试包含原 JVM 退出、远端回执丢失和替换 JVM 继续 | 需要由适配器掌握单轮推理与提交点。使用特殊 Provider 结构时应先补序列化与回放样本 |
| Spring Boot Starter | 仅对指定的 ChatClient Bean 添加 DurableTurnAdvisor，支持同步、流式消费和具名工具 | 单条用户文本，要求显式 Session 及请求号。已有应用自行运行的循环不会自动得到内部检查点 |
| TypeScript Harness | 独立 OpenAI 兼容请求、流式归并、工具匹配、检查点还原与重试。和 Java 使用相同协议 | 两种 Harness 的原生消息格式不同，接管必须符合原 Harness 和状态格式 |
| AgentScope Java 2.1.0-SNAPSHOT | `agentscope,managed-worker` 构建独立 JVM Worker。通过 OpenAI 客户端访问模型，可独立部署 | 需要本地快照，模型连接仅支持 OpenAI Chat Completions |
| AgentScope Java 2.1.0-beta2 | `agentscope` profile 提供适配器与 Starter。DurableScopeAgent 受理原生 Msg，HarnessAgentAdapter 复用 Model、Toolkit 和中间件 | 自定义 Adapter 必须持有模型步骤。未验证任意 ReAct 实现中途注入，未提供旧存储的直接导入 |
| Pi Worker | 使用 `@earendil-works/pi-coding-agent` 1.10.0 的 AgentSession、项目指引、技能、模板与原生工具。Agent 可内嵌，也可独立运行 | Runtime 跟踪工具执行、重试与独立压缩步骤。禁用 SDK 自主压缩、自动重试及未授权扩展 |
| Codex Worker | 使用真实 `codex app-server` 的 stdio 动态工具与 `thread/resume`。以原生 Thread 记录和已提交的整批工具结果接管 | 启动时检查 Codex CLI 实验协议。新检查点绑定 CLI 构建版本。使用 Responses API，无法迁移未提交的内部推理和正在运行的宿主进程 |
| Pi 委派工具 | 安装 Pi 扩展，使用 `/agentrt-tasks` 查回已委派任务 | 管理被委派的任务。外层 Pi 自身模型步骤与本地工具由宿主负责 |
| Codex、Claude Agent SDK 委派工具 | stdio MCP 提供发起任务、追加请求、查询和取消。提供 Codex TOML 和 Claude 参数构造函数。MCP 真实客户端握手与委派通过 | 未在第三方完整交互产品中登录联调，不承诺恢复其原始 AgentLoop |
| ACP | stdio 协议初始化、新建与重载、文本请求、进度、权限选择、取消。用协议客户端与 CLI、SDK接续 | 暂无独立原生 App。文件和终端执行通过显式授权的 Hands，未声明 IDE 的全部文件或终端扩展能力 |

对照 [Pi 扩展接口](https://raw.githubusercontent.com/earendil-works/pi/main/packages/coding-agent/docs/extensions.md)、[Codex MCP 配置](https://developers.openai.com/codex/mcp) 和 [Claude Agent SDK MCP 配置](https://platform.claude.com/docs/en/agent-sdk/mcp)。外层宿主可使用 `agentrt_start`、`agentrt_follow_up`、`agentrt_status` 和 `agentrt_cancel` 管理委派任务。

## 接管任务和恢复阅读进度

同一个服务的 Worker 可以通过[进程内通知、HTTP 长轮询或 RocketMQ](../zh/runtime/dispatch.md)发现任务。能否接管取决于 Harness、状态版本、租约和执行环境。切换通知机制不会转换 Harness 的私有状态。

客户端通过[事件游标](../zh/runtime/subscriptions.md)恢复阅读进度。跨副本续读要求副本访问同一份会话数据。迁移到其他服务时需要显式传递选定的上下文，原执行权仍归源服务管理。

## 哪些动作可以自动续接

| 中断位置 | Runtime 与执行端的行为 |
| --- | --- |
| 提交后丢失回执 | 原请求号重试，从持久回执取原 Turn。相同请求号携带不同载荷会被拒绝 |
| 模型输入已记录，完整输出尚未提交 | 消耗原重试预算，使用已保存输入。供应商可能已计费。预览不能驱动执行 |
| 工具意图已提交 | 按原 callId 与 executionId 找回进度。同名同参的并行调用仍有各自标识 |
| 本地工具随进程退出 | 已记账结果直接复用。没有确定结果且无法安全重试时需查证。进程内函数无法从执行到一半的指令恢复 |
| HTTP 或 MCP 工具已受理 | 优先按原执行号查询。MCP 工具发现无法证明查询与幂等能力，接入时需声明实际操作。结果未知时人工核实 |
| 用户设备离线 | 按原绑定等待。重连后读取本地持久记录，只有清单匹配且无冲突才允许移交。文件同步由工作区提供方完成 |
| 审批和回调 | 保留互动标识与等待状态，按角色处理。第一份有效决定生效。恢复后由原 Thread 中匹配的 Worker 取结果 |
| 上下文回填 | 通过结果标识、提交号、执行代际和原生消息核对归属。已确认回填后重连不会再向模型放入第二份同一结果 |
| 取消与截止时间 | 拒绝过期 Worker 写入，排队中的任务也会被清理。外部调用已发生时可能保持取消中直至查证 |

## 多个本地工具如何恢复

同一批里有多个 `local` 回调时，Runtime 每次只把一个本地调用交给 Agent Worker。收到该项结果后，才交付下一项。远程工具仍可并行推进，全部结果按原调用顺序回填。取消请求时，已经发出且结果不明的调用需要查证，尚未发出的本地调用可直接取消。

工具执行器从回调上下文读取 `executionId` 作为业务幂等键。Spring AI 的 `ToolCallback.call(input, toolContext)` 通过 `toolContext.getContext().get("executionId")` 读取。TypeScript 回调通过第二个参数取得 `executionId`、`attemptId` 和 `signal`。这些标识由 Runtime 分配，工具不应信任模型参数中同名的字段。

只有工具服务能按同一业务键去重时，才把本地工具声明为 `idempotent: true`。执行实例退出或回调抛错后，Runtime 保持 `executionId`，每次尝试重新分配 `attemptId`。本地工具的 `maxAttempts` 包含首次执行，默认 3，允许 1 到 20。耗尽次数或无法安全重试时，状态变为 `unknown`，Turn 等待 `reconcile`。由管理员按原执行号核对外部结果并登记证据。工具明确返回失败结果和缺少结果是两种状态，前者直接回填给 Agent。

## 接管能力

| 接入路径 | 可验证边界 | 未覆盖 |
| --- | --- | --- |
| Pi Coding Agent Worker | L3，恢复原生消息、工具结果及展开后的输入 | 用户交互式终端与任意扩展的私有内存 |
| Codex App Server Worker | L3，重开原生线程，按调用标识回填整批动态工具结果 | 任意外部 CLI 会话的热接管、跨版本迁移 |
| Pi 扩展工具 | L1，跟踪 Runtime 接收的委派任务 | L2–L4 的 Pi 会话与原生循环 |
| Codex MCP | L1，发起、追问、查状态、取消 | L2–L4 的 Codex 进程和内部步骤 |
| Claude Agent SDK MCP | L1，按任务号重连 | L2–L4 的宿主会话、模型与工具 |
| Spring AI ChatClient | L3，Advisor 链保留工具意图。Runtime 受理后才准许执行 | 其他 Advisor 自行产生的外部副作用 |
| AgentScope HarnessAgent | L3，`agentscope-harness` 和 `AGENTRT_WORKSPACE` 启动原生输入准备，中间件处理后的消息在模型边界冻结。执行日志由 Runtime 持有，准备输入时关闭工作区的本地 Thread Journal，避免接管时争用写锁。并行工具按原顺序回填，向 Chat Completions 发送的每条工具消息只对应一个 callId | 仅运行显式绑定的工具。未保存任意中间件的内存和 Java 调用栈 |
| 显式 Handler | L4 仅覆盖声明的检查点、应用状态和操作 | 未登记的外部调用 |

L2 代表重开原生会话并按能力重试任务。L3 增加模型或工具边界控制。L4 要求可恢复执行步骤及业务状态。第三方宿主扩展的验证范围限于委派协议，宿主内部行为仍需逐版本验证。

## 声明执行方式

[直接编排](programs.md)使用 Java `DurableProgram` 或 TypeScript `defineProgram`。只有通过 SDK 登记的操作才参与确定性重放。原生 Harness 和逐阶段 Handler 继续使用下列接口。

Java 的 `DurableAgent<S>` 和 TypeScript 的 `defineAgent<S>` 按阶段调用 Handler。`DurableContext` 的 `tools` 一次登记有序的并行调用，用 `apply` 确认已处理的全部结果。通过 `await`（Java）或 `wait`（TypeScript）保存等待条件。`infer` 登记输入，`respond` 提交结构化模型结果，下一次 `ready` 可读取 `modelResult`。`complete` 完成原任务。每次只返回一个转换，需跨实例保留的业务字段写入 `businessState`。工具绑定可标记 `activity: true`，执行路径仍受相同审批和查证约束。

默认由 Agent Worker 推理。定义设定 `modelExecution: "worker"` 后，Agent 交出模型操作并释放租约。用同一种 Harness 编码启动第二个 Worker，为其凭据配置 `workerRole: "model"`，并匹配 `modelRoutes`、`queues`、`definitionVersions` 和 `capabilities`。模型 Worker 只能提交响应或失败。原 Agent 可以离线，任一兼容 Agent Worker 可以读取已提交结果并继续。排队等待模型 Worker 时不占模型尝试次数。模型接入令牌及密钥由部署环境提供，禁止放进 `modelInput`、状态和日志。

Session 创建时保存定义及 Skill 修订号。检索结果随每一步模型输入保存。准备阶段读取失败时任务挂起，新实例恢复已提交的模型步骤时使用原材料。删除或撤销授权仍优先于恢复。对需要重新获取机密内容的应用，适配器必须在旧引用不可用时明确中止。
