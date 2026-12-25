# Agent 框架调研报告：从单 Agent 循环到企业级 Graph + Harness + Durable

> **报告日期**：2026-12-21  
> **调研范围**：LangGraph、OpenAI Agents SDK、Claude Agent SDK、Microsoft Agent Framework（MAF）、Google ADK、CrewAI、PydanticAI、LangChain4j、AgentScope Java 2.x、Spring AI Alibaba 2.1（含 AgentScope 集成），以及 Embabel、LangGraph4j、Koog、Mastra 等生态补充  
> **代码基线**：`alibaba/spring-ai-alibaba` `main` @ `9e9d9b076`，版本 `2.1.0.2-SNAPSHOT`；Spring AI `2.1.0`；Spring Boot `4.2.0`；Java 17  
> **AgentScope 基线**：starter 默认 `agentscope-core 2.0.5`（Harness 可选），Durable 使用 `2.1.0-beta2`，Sandbox 使用 `agentscope-runtime-sandbox-core 1.0.2`  
> **证据口径**：本仓库源码审计 + 官方发布说明/文档 + 第三方横向对比 + GitHub 元数据快照（详见 §1.3、附录 A）  
> **一句话结论**：2026 年 Agent 框架的竞争焦点，已从“能否跑通 ReAct 循环”转向“能否在 Graph/Workflow 上提供可控编排，并叠加上下文工程、权限与 HITL、持久化、沙箱和互操作协议”。Spring AI Alibaba × AgentScope 是“**控制面（Graph）与执行面（Harness/Agent）分离**”这一趋势在 Java 生态的代表性实践，也是当前本仓库最重要的架构增量。

---

## 0. 执行摘要（BLUF）

### 0.1 五个核心发现

1. **没有“唯一最佳框架”，只有“最适合失败模式与组织约束的组合”。**  
   Python 生态以 LangGraph、OpenAI Agents SDK、Claude Agent SDK、CrewAI、PydanticAI 为主；.NET/Azure 是 Microsoft Agent Framework；GCP/Gemini 是 Google ADK；Java/Spring 企业市场则是 Spring AI Alibaba、AgentScope Java、LangChain4j、ADK Java、Embabel 等并存。

2. **“Graph + Harness + Durable”正在成为企业级标准形态。**  
   LangGraph 在 StateGraph 上叠加 middleware 与持久化；MAF 同时提供 graph workflows 与 Harness Agent、Durable Extension；Google ADK 提供 Workflow Runtime 与 Agent Runtime/AgentTool；AgentScope Java 2.x 用 `ReActAgent` 推理内核 + `HarnessAgent` 工程化层 + Durable/Sandbox；Spring AI Alibaba 用 `StateGraph` + `BaseAgent` + 检查点 + HITL/权限 + Starter 体系。各家的名词不同，但收敛方向一致。

3. **Java/Spring 生态已出现覆盖面较完整的候选组合（本报告判断）。**  
   就本报告维度与证据而言，Spring AI Alibaba 2.1 在**图编排、检查点、中断/恢复、上下文工程、权限与 A2A**上覆盖较完整；AgentScope Java 2.x 在**Workspace、长期记忆、Subagent、Skills、PermissionEngine、Sandbox、分布式状态**等 Harness 能力上覆盖较完整。二者的集成不是重复造轮子，而是把 AgentScope 原生 Agent 变成 SAA Graph 可编排的节点。

4. **本仓库的集成设计有四个值得复用的架构原则**：  
   - **包装而非重写**：`AgentScopeAgent` 适配 `ReActAgent`/`HarnessAgent`，不复制其循环；  
   - **历史所有权显式化**：Graph 管理 / AgentScope 管理 / 单次隔离三选一，有明确地址与清理规则；  
   - **副作用边界显式化**：工具状态按调用隔离、按轮次汇总、成功后提交，失败/取消/暂停不提交；  
   - **控制面复用、执行面替换**：Routing、HITL、Checkpoint、Streaming 由 Graph 统一，执行交给 AgentScope。

5. **当前组合的主要成本不是能力，而是兼容性与成熟度。**  
   **已由官方 README 明确识别的冲突**包括 victools 4.38 vs 5.0 的 JSON Schema 生成器冲突、networknt 2.0.0 vs 3.0.1 的校验器冲突；**需进一步验证的潜在风险**包括 AgentScope 2.0.5 与 2.1.0-beta2 的 API 漂移（由反射兼容与 beta 状态推断）、Sandbox Runtime 1.0.2 与 starter 所用 AgentScope core 2.0.5 之间的版本来源差异，以及 `2.1.0.2-SNAPSHOT` 自身的非最终版本状态。事实与假设的划分见 §1.3 与附录 D。

### 0.2 一页选型速查

| 场景 | 首选 | 次选 | 关键理由 |
|---|---|---|---|
| Java/Spring 企业，需要审计、中断、恢复、多 Agent 编排 | **Spring AI Alibaba 2.1**（+ AgentScope starter） | AgentScope Java 2.x 独立使用 | StateGraph、检查点、HITL、A2A、Studio 完整；Spring Boot 4/Spring AI 2.1 对齐 |
| 重 Harness：多租户、Workspace、长期记忆、Skills、Sandbox | **AgentScope Java 2.x**（或作为 SAA 执行面） | Microsoft Agent Framework Harness | Workspace/AgentStateStore/DistributedBackend/PermissionEngine/Sandbox 完整 |
| Python 复杂工作流、并行分支、时间旅行、可控 HITL | **LangGraph** | MAF（.NET/Python） | 图运行时、每步检查点、interrupt/resume 成熟，生态大 |
| 快速多角色原型（内容、研究、运营） | **CrewAI** | OpenAI Agents SDK | role/goal/backstory 与 Flows 上手最快 |
| 类型安全、小服务、低 lock-in | **PydanticAI** | OpenAI Agents SDK | 类型化输出、durable 多引擎、低厂商绑定 |
| 编程/运维型自主 Agent | **Claude Agent SDK** | OpenAI Agents SDK sandbox agents | 权限模式、hooks、子 Agent、自动压缩成熟 |
| .NET/Azure 企业 | **Microsoft Agent Framework** | — | 本报告候选范围内的首选 .NET 方案；Durable Extension 与 Foundry 集成 |
| GCP/Gemini、语音实时 | **Google ADK** | — | Workflow Runtime、Gemini Live、Agent Runtime/Cloud Run |
| Java 但不用 Spring Boot、偏声明式 AI Services | **LangChain4j** | Spring AI Alibaba | AI Services 声明式接口；agentic 模块仍为 beta/experimental |
| Java 目标导向规划（goal-oriented） | **Embabel** | Spring AI Alibaba | 类型化 `@Action` + planner；需要 Java 21/Boot 4.1 |

---

## 1. 调研背景与方法

### 1.1 问题定义

本报告回答的决策问题是：

> **在 2026 年底的 Java/Spring 企业技术栈下，应如何为“需要可控编排、可中断恢复、可审计、可能长期运行”的 Agent 应用选择框架，以及 Spring AI Alibaba 与 AgentScope 的集成设计是否值得作为主力架构方向？**

拆解为五个子问题：

1. 主流框架各自的**核心抽象**是什么？它们是不是同一层的东西？
2. 生产环境真正需要的**状态、恢复、HITL、权限、上下文工程、沙箱**，各家覆盖到什么程度？
3. Spring AI Alibaba × AgentScope 的集成，相比“单用某个框架”有什么增量？代价是什么？
4. 不同组织、不同场景应如何选型？有哪些“不要选”的场景？
5. 一份高质量的架构调研报告，应采用什么方法与证据标准？

### 1.2 调研范围与不做什么

**纳入**：上述 Agent 框架/运行时及其官方文档、发布说明、公开代码与仓库数据。

**不纳入深度评测**：纯模型 SDK（如 DashScope SDK）、纯 RAG 框架（如 LlamaIndex）、低代码工作流平台（如 n8n）、已停止演进的 AutoGen/Semantic Kernel（仅作为历史背景）、托管商业服务（LangSmith Deployment、Foundry Hosted Agents 等仅作部署背景提及）。

**不做**：统一模型质量 benchmark、统一吞吐/延迟压测。原因见 §1.3 与 §8.5：这些数据高度依赖模型、工具、网络与业务负载，脱离场景的单一分数会制造虚假精确。

### 1.3 证据来源与可信度分级

| 等级 | 证据类型 | 本次使用示例 | 使用原则 |
|---|---|---|---|
| **A** | 本仓库源码审计、Release Notes、PR/Commit、测试用例 | `AgentScopeAgent.java`、`AgentScopeRun.java`、`AgentScopeToolState.java`、`DurableAgent.java`、`AgentScopeContractTest`、PR `#5192`、`#5165`、`#5202` | 可直接支撑事实判断；优先于任何二手描述 |
| **B** | 项目官方文档、官方博客、官方 README | AgentScope 2.0 官方博客、AgentScope Java Release Notes、本仓库 `docs/graph-engineering.md`、starter README、LangChain4j agentic 文档 | 可支撑设计与定位判断；注意厂商叙事偏差 |
| **C** | 第三方横向对比、行业文章 | Speakeasy 2026 comparison、howtodoinjava Java frameworks comparison、LangChain 官方对比页（作为厂商视角，降一级） | 用于校准全景与交叉验证，不作为唯一依据 |
| **D** | GitHub stars/forks、社区热度 | 附录 A 的数据快照 | 只反映“关注度”，不反映生产能力；权重很低（生态成熟度仅 5%） |

> **关键纪律**：报告中的“事实”必须可追溯到 A/B 级材料；由事实推出的“判断”标注为判断；尚未验证的“假设”必须显式写出，例如“2.1.0-beta2 的 Durable 在跨进程恢复下是否满足业务幂等，需要 POC 验证”。

### 1.4 评估维度与权重

权重面向“Java/Spring 企业级、需长期运行与治理”的决策场景设置；若组织场景不同，应重算权重（§8.6）。

| 维度 | 权重 | 评估要点 | 主要证据来源 |
|---|---:|---|---|
| 可控编排 | 20% | 显式 Graph/StateMachine、条件路由、循环、并行、嵌套、子图；确定性边界 | 源码 + 官方文档 |
| 状态与恢复 | 15% | checkpoint、失败恢复、时间旅行、跨进程恢复、增量状态、租约/并发控制 | 源码 + 官方文档 |
| 上下文工程 | 15% | 压缩、摘要、长记忆、指令渲染、上下文隔离、工具结果落盘 | 源码 + 官方文档 |
| HITL 与权限 | 15% | interrupt/resume、人工审批、工具 allow/ask/deny、权限策略、安全默认值 | 源码 + 官方文档 |
| 多智能体 | 10% | Sequential/Parallel/Routing/Loop/Supervisor/Handoff/Subagent/远程 A2A | 源码 + 官方文档 |
| 分布式与沙箱 | 10% | 多副本状态、多租户隔离、Durable 任务、执行沙箱、远程代理 | 源码 + 官方文档 |
| Java/Spring 适配 | 10% | 语言、Spring Boot/Spring AI 契合度、依赖冲突、社区与文档 | 源代码 + 官方资料 |
| 生态成熟度 | 5% | GA/Beta 状态、版本稳定性、许可、集成数量、社区活跃 | Release Notes + 仓库数据 |

---

## 2. Agent 框架市场全景

### 2.1 五个主要流派

> 一个框架可能横跨多个流派；下表按“**首要抽象**”归类，避免把集成框架与编排框架混为一谈。

| 流派 | 代表框架 | 核心抽象 | 优势 | 典型风险 |
|---|---|---|---|---|
| **A. 显式图/状态机编排** | LangGraph、Spring AI Alibaba Graph、Microsoft Agent Framework Workflows、Google ADK Workflow Runtime、LangGraph4j | Node / Edge / State / Checkpoint | 控制流可审计、可测试、可回放；并行/分支/嵌套自然 | 学习曲线；过度图化会把简单任务做重 |
| **B. 轻量循环 + Handoff/Tools** | OpenAI Agents SDK、Claude Agent SDK、PydanticAI、AgentScope `ReActAgent`（轻量使用时） | Loop / Runner / Handoff / Tool | 上手快、贴近模型调用；适合对话与单任务 | 确定性弱；复杂恢复通常要外接 durable 引擎 |
| **C. 角色/团队协作** | CrewAI、AutoGen（已被 MAF 接替） | Role / Goal / Backstory / Crew / Flow | 多角色原型最快；业务语言自然 | 黑盒调试、层级委派不稳定、token 成本不可控 |
| **D. 企业 Harness/运行时** | AgentScope Java 2.x、MAF Harness Agent、Claude Agent SDK、OpenAI sandbox agents | Workspace / Memory / Permission / Sandbox / Subagent / Skills | 直接面向长期运行、多租户、安全执行 | 组件多、配置复杂、版本演进快 |
| **E. 模型/工具集成层** | Spring AI、LangChain4j、LangChain | ChatModel / ChatClient / Tool / RAG / Memory | 模型、工具、RAG、MCP 生态最广 | 不是完整的编排/运行治理方案，需要与 A/B/D 组合 |

**结论**：选型时最常见的错误是“**跨层比较**”——拿 LangChain（集成层）对比 LangGraph（编排层），或拿 CrewAI（角色抽象）对比 MAF Workflows（图运行时）。正确做法是先确定自己在选“控制面、执行面还是集成面”。

### 2.2 2026 年的四个趋势

1. **图编排与 Agent 循环融合**：LangGraph 引入 middleware，SAA 用 `StateGraph` 承载 `ReactAgent`，MAF 同时提供 graph workflows 与 Harness Agent，ADK 提供 Workflow Runtime + LlmAgent，AgentScope 用 `HarnessAgent` 扩展 `ReActAgent`。  
2. **Harness 成为分水岭**：上下文压缩、长期记忆、Workspace、Skills、Subagent、权限、沙箱，正在从“应用自己写”变成“框架内置能力”。  
3. **Durability 与暂停语义标准化**：LangGraph 的 `interrupt()`/`Command(resume)`、SAA 的 `InterruptionMetadata`/task checkpoints、MAF 的 Durable Extension、AgentScope Durable、OpenAI SDK 外接 Dapr/Temporal/DBOS/Restate，都在回答同一个问题：**Agent 如何跨进程等待并恢复**。  
4. **互操作协议与混合编排**：MCP（工具）、A2A（Agent 间通信）、AG-UI（前端事件）、OpenTelemetry（观测）正在成为跨框架公共层；SAA 通过 `spring-ai-alibaba-starter-agentscope` 编排 AgentScope Agent，是“框架互相编排”的早期工程样本。

---

## 3. 主流框架画像

### 3.1 LangGraph

| 项 | 要点 |
|---|---|
| 定位 | 面向有状态、长运行 Agent 的低层编排运行时；Python / TypeScript；MIT；约 46.6k stars |
| 编排 | `StateGraph`（节点/边/循环/并行）、Functional API、subgraph；LangChain 高层层叠其上 |
| 状态 | 每个 super-step 检查点；`InMemorySaver` 开发，Postgres/Redis 生产；`Store`/LangMem；支持 time travel |
| HITL | `interrupt()` 暂停节点 + `Command(resume=...)`；v1 middleware 提供审批模式 |
| 上下文 | 需要显式裁剪或用 middleware；LangSmith 观测/Studio 调试 |
| 多智能体 | 子图、swarm、`RemoteGraph`、subagents-as-tools、handoffs |
| 工具 | MCP 适配器与大量集成；LangSmith Deployment 为商业平台 |
| 适合 | Python 复杂工作流、需要强恢复/分支/回放的 LLM 应用 |
| 短板 | 抽象层级较深、调试曲线陡；Python/TS 为主，Java 组织需额外多语言治理；托管平台付费 |

### 3.2 OpenAI Agents SDK

| 项 | 要点 |
|---|---|
| 定位 | 极简 Agent 循环 SDK；Python / TypeScript；MIT；约 31.4k stars |
| 编排 | `Runner` 命令式循环、handoffs、`agent.as_tool()`、sandbox agents；无声明式图与原生并行节点 |
| 状态 | Sessions 可选（SQLite/Redis/SQLAlchemy/OpenAI Conversations）；**无与 LangGraph 对等的原生检查点**；durable 依赖 Dapr/Temporal/Restate/DBOS |
| HITL | 内置 human-in-the-loop、guardrails、sandbox approvals |
| 上下文 | 依赖调用侧管理；托管会话可选 |
| 多智能体 | handoffs 一等公民；可并行工具但无声明式图 |
| 工具 | 托管 WebSearch/CodeInterpreter/ImageGeneration/HostedMCP + 原生 MCP；默认 tracing |
| 适合 | OpenAI 生态内快速交付、简单 handoff 链、需低门槛 SDK |
| 短板 | 托管工具有 OpenAI 绑定；复杂流程控制与恢复不如图运行时；无原生 checkpoint |

### 3.3 Claude Agent SDK

| 项 | 要点 |
|---|---|
| 定位 | 面向编码/研究/运维的 Claude Code Agent 循环；Python / TypeScript；代码 MIT、受 Anthropic 商业条款约束；Claude 模型限定 |
| 编排 | 无 graph/workflow 原语；由 Claude 自主决定工具调用与委派 |
| 状态 | 会话 continue/resume/fork；本地 JSONL 转录，可配 `SessionStore`；自动压缩；`CLAUDE.md` 持久规则 |
| HITL | 权限模式、allow/deny 规则、hooks、`canUseTool` 回调；`max_turns`/`max_budget_usd` 预算上限 |
| 上下文 | 自动压缩 + 持久规则；子 Agent 独立上下文 |
| 多智能体 | `agents` 定义的子 Agent，支持并行；限制嵌套深度/并发/花费 |
| 工具 | 内置文件/Shell/Web + MCP（含进程内 MCP） |
| 适合 | 强权限管控的编码/研究/运维 Agent；高度自主、少人工编排 |
| 短板 | Claude-only；无确定性图；容器重启后本地转录不自动持久；Managed Agents 有合规限制 |

### 3.4 Microsoft Agent Framework（MAF）

| 项 | 要点 |
|---|---|
| 定位 | AutoGen + Semantic Kernel 的后继者；.NET / Python + 独立 Go SDK；MIT；2026 年活跃 |
| 编排 | Agent 抽象 + graph workflows（sequential / concurrent / handoff / group collaboration）；Harness Agent 面向长任务 |
| 状态 | `AgentSession` 可序列化；context providers；Harness 持久历史与压缩；Durable Extension 基于 Durable Task（Azure Functions 或自托管 worker） |
| HITL | Workflow 人工介入；Harness 的 standing tool approvals |
| 上下文 | Harness 管理历史与压缩 |
| 多智能体 | 图工作流、background agents、handoff/group 模式；支持 A2A/MCP/OpenAI-compatible endpoints |
| 工具 | 中间件与多模型提供商（Foundry/Azure/OpenAI/Anthropic/Ollama/GitHub Copilot SDK）；Shell 执行 |
| 适合 | .NET/Azure 企业、需要 durable workflow 与 Microsoft 生态 |
| 短板 | 无 TypeScript；Python 自托管资料标注为 prerelease；默认偏 Azure；Java 不在支持范围 |

### 3.5 Google ADK

| 项 | 要点 |
|---|---|
| 定位 | Google 的 Agent Development Kit；Python / TypeScript / Java / Go / Kotlin；Apache-2.0；Python 约 22.7k stars，Java 约 1.8k stars |
| 编排 | LLM 驱动 Agent + 图式 Workflow Runtime；sequential/parallel/loop/retry、fan-out/in、嵌套工作流 |
| 状态 | `Session` / `State` / `Memory` 分离；`SessionService`/`MemoryService`；内存实现仅开发；Memory Bank 需 Agent Runtime |
| HITL | 内置工具确认与 workflow human-in-the-loop |
| 上下文 | context filtering、summarization、token 统计；Memory Bank |
| 多智能体 | LLM transfer、AgentTool、Task API 的层级委派；无角色原语 |
| 工具 | 预置工具、自定义函数、OpenAPI 规范、MCP |
| 观测/部署 | Dev UI、事件/状态检查、评估；Cloud Trace；Agent Runtime / Cloud Run / GKE |
| 适合 | GCP/Gemini 生态、语音实时（Gemini Live 双向流）、多语言组织 |
| 短板 | 托管记忆与一键部署依赖 Google Cloud；API 面大；Java SDK 相对年轻 |

### 3.6 CrewAI

| 项 | 要点 |
|---|---|
| 定位 | 角色驱动多智能体框架；Python；MIT；约 62.1k stars |
| 编排 | Crew（role/goal/backstory）+ sequential/hierarchical process；Flows 提供事件驱动 `@start`/`@listen`/`@router` |
| 状态 | 统一 `Memory`（LanceDB 默认）；无原生检查点/跨进程恢复语义 |
| HITL | 文档化程度较低；不是其设计重点 |
| 上下文 | 角色上下文与记忆；缺少系统化压缩/恢复策略 |
| 多智能体 | 角色、目标、背景与委派为一等公民；层级委派可能不稳定；token 成本可能放大；无内置 token cap |
| 工具 | 20+ LLM 提供商、40+ 内置工具、MCP |
| 观测 | AMP tracing / OpenTelemetry（Basic 计划）；回调是已知痛点 |
| 适合 | 内容/研究/运营的多角色快速原型；Flows 可补确定性控制 |
| 短板 | 黑盒调试、层级委派可靠性、成本控制、复杂分支不如图框架 |

### 3.7 PydanticAI

| 项 | 要点 |
|---|---|
| 定位 | 类型安全 Agent 框架；Python；MIT；约 21.8k stars |
| 编排 | 以类型化输出为中心的单 Agent；`pydantic-graph` 状态机；无 role 抽象 |
| 状态 | 默认无状态；`Conversation`/`ConversationStore` 支持冲突检测与 fork；Harness 提供快照与跨会话记忆；durable 支持 9 种引擎 |
| HITL | Harness guardrails 可要求审批；human-in-the-loop 工具审批；无内置 handoff 列表 |
| 上下文 | Harness 快照与记忆；需要自行设计压缩策略 |
| 多智能体 | Agent 可把另一个 Agent 的 `run` 当工具；Harness `SubAgents`；图式编排 |
| 工具 | 类型化装饰函数、依赖注入、MCP、AG-UI、Vercel AI、ACP、A2A（fasta2a） |
| 观测 | 全链路 OpenTelemetry；Logfire/AI Gateway 商业版 |
| 适合 | 类型安全、输出校验、预算/用量限制、低 lock-in 的 Python 服务 |
| 短板 | 生态较小；无角色抽象与原生 handoff 列表；无内置认证/RBAC |

### 3.8 LangChain4j（及 Java 生态补充）

| 项 | 要点 |
|---|---|
| 定位 | Java 侧模型/工具/RAG 集成层，正补 agentic 能力；Apache-2.0；约 13.5k stars |
| 编排 | AI Services 声明式接口；`langchain4j-agentic`（1.22.0-beta32，experimental）提供 sequential/parallel/loop/conditional/supervisor/planner；`AgenticScope` |
| 状态 | 依赖聊天记忆与调用方存储；agentic 模块尚在演进 |
| HITL | 提供基础人工介入/guardrails；生产级中断恢复需组合 |
| 多智能体 | Sequence/Parallel/Loop/Supervisor/Planner/A2A；声明式 API 观感类似 Spring，但不绑定 Spring |
| 工具 | MCP、A2A、Quarkus/Helidon/Micronaut 集成 |
| 适合 | Java 非 Spring Boot 团队、喜欢 AI Services 声明式风格的集成层 |
| 短板 | agentic 模块 beta/experimental，API 变更风险；State/Runtime 治理弱于 SAA/AgentScope |

**Java 生态补充**：

- **Embabel 1.5.3**（Apache-2.0，Java 21 + Boot 4.1）：基于 Spring AI，类型化 `@Agent`/`@Action`/`@AchievesGoal` + planner；适合“目标驱动、动作编排”，不适合简单查询；基线最重（Java 21 + Boot 4.1）。
- **LangGraph4j**（1.8 LTS / 1.9.7 experimental）：图编排的 Java 实现，可与 LangChain4j/Spring AI 集成；成熟度/生态弱于 SAA。
- **Koog**（JetBrains，Kotlin/JVM，JDK 17，兼顾 JS/WASM/iOS）：Kotlin 团队的 agent 框架，Java 企业主选仍偏 SAA/AgentScope。
- **Google ADK Java**（预发布）：GCP/Gemini 场景可选，整体生态仍偏 Python。
- **Spring AI**：模型接入、ChatClient、Advisors、Tool Calling、RAG、Memory、MCP 的基础层；没有专门的多 Agent 编排 API，通常作为 SAA 的底座。
- **Semantic Kernel Java**：微软已把新 Agent 方向指向 MAF，Java 侧迁移路径不清晰，不建议新项目采用。

### 3.9 AgentScope Java 2.x

| 项 | 要点 |
|---|---|
| 定位 | 面向分布式、生产级、长运行 Agent 的 Java 框架；Apache-2.0；约 6.7k stars；AgentScope 2.0.0 GA 于 2026-07-10；2.0.x 维护线（starter 默认 2.0.5）；2.1.0-beta2 提供 Durable 协议 |
| 双层架构 | `ReActAgent` 无状态推理内核 + `HarnessAgent` 工程化层 |
| 编排 | 以 Agent 自身推理循环与 Subagent/Plan/Workspace 为主；不是显式 StateGraph 框架 |
| 状态 | `AgentStateStore` 按 `(userId, sessionId)` 分区；`DistributedBackend` 支持 Redis/OSS/MySQL/PostgreSQL/COS；跨副本会话恢复；Sandbox 状态快照 |
| 上下文工程 | 结构化压缩、工具结果落盘/引用、大参数截断、文件工具 read-before-edit；双层长期记忆（每日流水 -> 蒸馏 `MEMORY.md`） |
| HITL/权限 | `PermissionEngine` 三态：allow / require user approval / deny；可按静态规则、工具类型与输入内容分析 |
| 扩展机制 | Middleware 五阶段（onAgent / onReasoning / onActing / onModelCall / onSystemPrompt）；28 种类型化 `AgentEvent` |
| 多智能体 | 声明式 subagent specs（YAML/Markdown）；运行时 `agent_spawn`/`agent_send` 同步/异步委派；子 Agent 事件可转发；支持直接与子 Agent 对话 |
| Workspace/沙箱 | Workspace 抽象 + 抽象文件系统（本地、树形、数据库、OSS）；Docker/Kubernetes/E2B 沙箱后端；沙箱管理生命周期/恢复/分布式 |
| Skills | 四层注册中心（Classpath/FileSystem/Nacos/Marketplace）+ SkillFilter；Skill 可投影到 Sandbox 执行 |
| 协议/生态 | A2A、MCP、AG-UI；模型注册与故障转移（Qwen/OpenAI/Anthropic/Gemini/DeepSeek/Ollama）；Spring Boot starter |
| 适合 | 企业级 Java Agent 平台、多租户、长运行、强沙箱/技能/记忆；或作为 SAA Graph 的执行面 |
| 短板 | 无显式图编排原语；1.x -> 2.0 有状态/API 破坏性变更；2.1 Durable 仍为 beta；Harness 组件多、运维复杂；社区规模小于 Python 头部 |

### 3.10 Spring AI Alibaba 2.1（含 AgentScope 集成）

| 项 | 要点 |
|---|---|
| 定位 | Java/Spring 的 Agentic/Workflow/Multi-agent 生产框架；Apache-2.0；约 11.3k stars；v2.1.0.1 tag，`main` 为 `2.1.0.2-SNAPSHOT` |
| 依赖基线 | Spring AI 2.1.0、Spring Boot 4.2.0、MCP Java SDK 2.2.0、Nacos 3.3.0、Java 17 |
| 模块 | `graph-core`（StateGraph/检查点/流式/状态）、`agent-framework`（ReactAgent + FlowAgent + hooks/permission/memory）、`studio`、`spring-ai-alibaba-sandbox`、`spring-boot-starters`（a2a-nacos、config-nacos、graph-observation、builtin-nodes、**agentscope**、**durable**）；仓库另含未列入根 `pom.xml` modules 的 `spring-ai-alibaba-admin`（独立 pom 构建） |
| 编排 | `OverallState`/`KeyStrategy`（REPLACE/APPEND/MERGE）、条件边、并行、嵌套子图；`ReactAgent`、`SequentialAgent`、`ParallelAgent`、`LlmRoutingAgent`、`LoopAgent` 与 AgentScope 路由；Supervisor 以示例中的 ReactAgent + `AgentTool` 实现（`FlowAgentEnum` 已声明 `SUPERVISOR`，但框架未提供 `SupervisorAgent` 类）；A2A/Nacos 分布式边 |
| 状态/恢复 | Checkpoint Saver：PostgreSQL/MySQL/Oracle/MongoDB/Redis/File/H2；增量消息、状态外置、task checkpoints、独立恢复、租约/并发控制、rolling upgrade |
| 上下文工程 | Hooks/Interceptors：摘要、消息更新策略、模型调用上限、工具调用上限、PII、Shell/Skill 工具注入、上下文压缩、结构化输出协商、Scoped/Preference Memory |
| HITL/权限 | 工具权限策略（默认允许/可配置 deny 或 require approval）、`HumanInTheLoopHook`、`ConsoleInteractionHandler`、`InterruptionMetadata` |
| 观测/流式 | `spring-ai-alibaba-starter-graph-observation`、Micrometer/OTel、typed streaming events、Studio SSE |
| AgentScope 集成 | `AgentScopeAgent`（包装 ReActAgent/HarnessAgent 为 BaseAgent/Node）、`AgentScopeRoutingAgent`（AgentScope Model 驱动路由/合并）、`starter-durable`（Durable Turn 节点）、`spring-ai-alibaba-sandbox`（AgentScope Runtime 工具） |
| 适合 | Java/Spring 企业、需要明确控制流、审计、恢复、权限与多 Agent；可混编 Spring AI 与 AgentScope Agent |
| 短板 | 2.1 线较新、SNAPSHOT 状态；Spring 绑定强；与 AgentScope 2.x 存在依赖版本冲突；系统组件多，治理成本高 |

### 3.11 其他值得关注的项目

| 项目 | 定位 | 结论 |
|---|---|---|
| Mastra | TypeScript/JS 全栈 Agent 框架，约 30.3k stars；许可证信息需单独核验 | 前端/全栈 TS 团队可评估；本报告不做深度比较 |
| Vercel AI SDK | TS 模型/UI 流式集成层 | 更像集成层，不是完整企业运行时 |
| smolagents / LlamaIndex | 轻量 Agent / RAG 为主 | 非本次企业级编排重点，未纳入评分 |
| n8n / Dify 等 | 工作流/低代码平台 | 与代码优先框架不同层；适合业务人员编排，不替代 SDK |

---

## 4. 横向对比

### 4.1 能力矩阵

| 框架 | 编排模型 | 状态/恢复 | 上下文/记忆 | HITL/权限 | 多智能体 | 分布式/沙箱 | 语言/许可 |
|---|---|---|---|---|---|---|---|
| **LangGraph** | StateGraph + functional | 每步 checkpoint、time travel、Postgres/Redis | 需 middleware/显式裁剪；LangSmith | interrupt/resume；middleware 审批 | 子图、swarm、RemoteGraph、subagents-as-tools | 平台化部署；无内置沙箱 | Py/TS；MIT |
| **OpenAI Agents SDK** | Runner loop + handoffs | Sessions；无原生 checkpoint；外接 durable | 调用侧管理；托管 Sessions | HITL + guardrails + sandbox approvals | handoffs、agent-as-tool | 托管工具；sandbox agents | Py/TS；MIT |
| **Claude Agent SDK** | 无图，自主 loop | 会话 continue/resume/fork；本地 JSONL | 自动压缩 + `CLAUDE.md` | 权限模式、hooks、`canUseTool`、预算 | 子 Agent、并行、深度/并发限制 | 本地/托管；内置文件/Shell | Py/TS；MIT 代码 + Anthropic 商业条款 |
| **Microsoft Agent Framework** | Workflows + Harness Agent | AgentSession；Durable Extension | Harness 历史/压缩 | Workflow HITL + standing approvals | Sequential/concurrent/handoff/group | Durable Task；Azure/自托管 | .NET/Py/Go；MIT |
| **Google ADK** | Workflow Runtime + LLM agents | Session/State/Memory 服务 | 过滤/摘要/token；Memory Bank | 工具确认 + workflow HITL | transfer/AgentTool/Task API | Agent Runtime/Cloud Run/GKE；代码执行器 | Py/TS/Java/Go/Kotlin；Apache-2.0 |
| **CrewAI** | Role-based Crew + Flows | Memory（LanceDB）；无 checkpoint | 角色上下文/记忆 | 较弱 | 角色/目标/背景、 delegation | 无内置分布式/沙箱 | Python；MIT |
| **PydanticAI** | 类型化 Agent + pydantic-graph | ConversationStore/Harness snapshot；durable 9 引擎 | Harness memory | guardrails/工具审批 | Agent-as-tool、SubAgents | 依赖宿主；无内置沙箱 | Python；MIT |
| **LangChain4j** | AI Services + agentic（beta） | 聊天记忆/调用方存储 | 基础记忆/RAG | 基础 guardrails/人工介入 | sequential/parallel/loop/conditional/supervisor/planner | 无内置分布式/沙箱 | Java；Apache-2.0 |
| **AgentScope Java 2.x** | ReActAgent + HarnessAgent | AgentStateStore + DistributedBackend；Durable beta | 四层防线压缩、双层长期记忆、Workspace | PermissionEngine allow/approval/deny | spawn/send、声明式 subagents、Skills | Redis/OSS/MySQL/PG/COS；Docker/K8s/E2B 沙箱 | Java 17；Apache-2.0 |
| **Spring AI Alibaba 2.1** | StateGraph + FlowAgents | 多后端检查点、增量、task checkpoints、租约 | hooks、摘要、压缩、scoped/preference memory | 权限策略、HITL hook、InterruptionMetadata | Sequential/Parallel/Routing/Loop + Supervisor（ReactAgent+AgentTool 示例）+ A2A | A2A/Nacos；Durable starter；Sandbox 工具 | Java 17；Apache-2.0 |
| **SAA × AgentScope** | SAA Graph 控制面 + AgentScope 执行面 | 双层：SAA checkpoint + AgentScope state store / Durable | SAA hooks + AgentScope Harness 能力 | SAA 权限/HITL + AgentScope PermissionEngine | SAA 编排 + AgentScope subagents | 检查点 + Durable + Sandbox | Java 17；Apache-2.0 |

### 4.2 场景化加权评分（1–5，权重见 §1.4）

> **说明**：评分是“架构判断”，不是 benchmark。打分依据来自 §1.3 的 A/B 级材料与 §3 的画像；1 表示明显缺失，5 表示生产级、证据充分。满分 5.00。生态成熟度仅占 5%，避免星标数主导。

| 框架 | 可控编排<br>(20%) | 状态恢复<br>(15%) | 上下文<br>(15%) | HITL权限<br>(15%) | 多智能体<br>(10%) | 分布式沙箱<br>(10%) | Java适配<br>(10%) | 生态<br>(5%) | **加权分** |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **SAA × AgentScope（组合）** | 5 | 5 | 5 | 5 | 5 | 4 | 5 | 2 | **4.75** |
| **Spring AI Alibaba 2.1** | 5 | 5 | 4 | 4 | 5 | 4 | 5 | 4 | **4.55** |
| **AgentScope Java 2.x** | 3 | 5 | 5 | 5 | 5 | 5 | 4 | 3 | **4.40** |
| **LangGraph** | 5 | 5 | 4 | 5 | 4 | 3 | 1 | 5 | **4.15** |
| **Microsoft Agent Framework** | 5 | 4 | 4 | 4 | 5 | 5 | 1 | 4 | **4.10** |
| **Google ADK** | 5 | 4 | 4 | 4 | 4 | 3 | 3 | 4 | **4.00** |
| **LangChain4j** | 4 | 3 | 3 | 3 | 4 | 2 | 5 | 3 | **3.40** |
| **Claude Agent SDK** | 2 | 3 | 4 | 5 | 3 | 3 | 1 | 5 | **3.15** |
| **PydanticAI** | 3 | 4 | 3 | 3 | 3 | 3 | 1 | 3 | **2.95** |
| **OpenAI Agents SDK** | 2 | 2 | 3 | 4 | 4 | 3 | 1 | 5 | **2.80** |
| **CrewAI** | 3 | 2 | 2 | 2 | 5 | 2 | 1 | 4 | **2.50** |

**读法**：

- 这不是“总排行榜”。如果组织是 Python 数据团队，“Java/Spring 适配”权重应降为 0，重算后 LangGraph/MAF/ADK 会上升。
- **SAA × AgentScope 在 §1.4 权重下排名最高，但不是“开箱产品”**：它要求团队管理两套框架的版本、依赖冲突、状态归属与迁移；生态成熟度给 2 分就是对此扣分。
- **Spring AI Alibaba 与 AgentScope Java 各有短板互补**：SAA 的 `可控编排` 与 Java/Spring 适配强，AgentScope 的 `上下文/权限/分布式沙箱` 强。组合方案的价值在于互补，而非“1+1=2 的功能堆叠”。

### 4.3 选型决策树

```mermaid
flowchart TD
  A{"是否有长期运行、审计、恢复、人工介入要求？"} -->|否| B["单 Agent / 简单工具调用"]
  B --> B1["Spring AI ReactAgent / OpenAI Agents SDK / PydanticAI / Claude Agent SDK"]
  A -->|是| C{"主要语言/生态？"}
  C -->|"Java / Spring"| D["Spring AI Alibaba 2.1 Graph"]
  C -->|"Python / TS"| E["LangGraph（复杂可控）<br/>或 OpenAI Agents SDK（轻量快速）"]
  C -->|".NET / Azure"| F["Microsoft Agent Framework"]
  C -->|"GCP / Gemini / 语音"| G["Google ADK"]
  D --> H{"是否需要强 Harness：多租户 Workspace、Skills、Sandbox、长期记忆？"}
  H -->|是| I["SAA Graph + AgentScope starter（或 AgentScope Java 2.x 独立）"]
  H -->|否| J["SAA Graph + ReactAgent + 权限/HITL"]
  I --> K{"是否需要等待外部审批/回执并跨进程恢复？"}
  K -->|是| L["SAA Graph + starter-durable（Durable HTTP/Embedded）"]
  K -->|否| M["Native AgentScopeAgent + Graph checkpoint"]
```

### 4.4 场景推荐矩阵

| 场景 | 推荐 | 备选 | 关键提醒 |
|---|---|---|---|
| 单 Agent、工具调用、快速上线 | Spring AI ReactAgent / OpenAI Agents SDK / PydanticAI / Claude Agent SDK | LangGraph（小图） | 不要为单循环引入整套 Harness/图 |
| 复杂分支、并行、审计回放 | LangGraph / SAA Graph / MAF Workflows / ADK Workflow | LangGraph4j（Java） | 先定义状态键策略与恢复点 |
| 企业多租户长运行 Agent | AgentScope Java 2.x Harness / SAA + AgentScope | MAF Harness + Durable | Workspace/Session 隔离、沙箱、配额、审计必须先设计 |
| 多角色快速原型 | CrewAI / OpenAI Agents SDK | AutoGen 已不推荐新项目 | 原型可黑白盒；但上生产前要补持久化/观测/成本上限 |
| 强权限管控的 Coding/Ops Agent | Claude Agent SDK / OpenAI sandbox agents | AgentScope Harness + Sandbox | 权限默认值、网络策略、代码执行安全 |
| 类型安全的业务编排 | PydanticAI / Spring AI Alibaba（Java） | LangChain4j（Java，评估 beta 风险） | 类型安全与恢复能力需同时评估 |
| GCP/Gemini 语音实时 | Google ADK | OpenAI Realtime + Agents SDK | 语音链路对时延与状态有额外要求 |
| 已有自有控制面，只补 Agent 执行 | AgentScope Java 2.x / SAA 作为执行节点 | 任意框架 + 适配层 | 历史所有权、事件桥接、工具状态提交需明确 |

---

## 5. 深度剖析：Spring AI Alibaba × AgentScope 集成

### 5.1 分层定位：控制面与执行面分离

这张图概括了当前集成的核心思想：

```mermaid
flowchart LR
  subgraph CP["控制面：Spring AI Alibaba Graph"]
    SG["StateGraph / CompiledGraph"]
    CK["Checkpoint / Resume / Task Checkpoints"]
    RT["Routing / Parallel / Loop / HITL / Interruption"]
    OBS["Typed Streaming Events / Studio"]
  end
  subgraph AD["适配层：starter-agentscope"]
    ASA["AgentScopeAgent"]
    ARN["AgentScopeRoutingAgent"]
    MSG["AgentScopeMessageUtils"]
    RUN["AgentScopeRun / ToolState"]
  end
  subgraph EX["执行面：AgentScope Java 2.x"]
    RA["ReActAgent"]
    HA["HarnessAgent"]
    WS["Workspace / Memory / Skills / Permission"]
    SB["Sandbox (Docker/K8s/E2B)"]
    DU["Durable Runtime"]
  end
  SG --> ASA
  SG --> ARN
  SG --> RT
  RT --> ARN
  CK --> SG
  SG --> OBS
  ASA --> RA
  ASA --> HA
  ASA --> RUN
  RUN --> MSG
  HA --> WS
  HA --> SB
  DU --> DUR["starter-durable: DurableAgent"]
  DUR --> SG
  SB --> TOOL["spring-ai-alibaba-sandbox: ToolkitInit -> ToolCallback"]
```

**一句话**：**SAA Graph 负责“工作怎么流转、状态怎么保存、何时暂停、如何审计”，AgentScope 负责“Agent 怎么想、工具怎么执行、Workspace/Sandbox/记忆怎么管理”。**

### 5.2 模块边界

| 模块 | 对 AgentScope 的依赖 | 职责 | 关键类/入口 |
|---|---|---|---|
| `spring-boot-starters/spring-ai-alibaba-starter-agentscope` | `agentscope-core 2.0.5`；`agentscope-harness` optional；测试含 `agentscope-extensions-model-dashscope` | 把 `ReActAgent`/`HarnessAgent` 接成 SAA `BaseAgent`；提供 AgentScope Model 驱动的 Routing | `AgentScopeAgent`、`AgentScopeRun`、`AgentScopeInput`、`AgentScopeMessageUtils`、`AgentScopeToolState`、`AgentScopeRoutingAgent`、`AgentScopeRoutingNode`、`AgentScopeRoutingMergeNode` |
| `spring-boot-starters/spring-ai-alibaba-starter-durable` | `agentscope-durable-runtime 2.1.0-beta2`、`agentscope-extensions-durable-jdbc 2.1.0-beta2` | 把 Durable Turn 做成可暂停/恢复的 Graph 节点；HTTP/Embedded 两种网关 | `DurableAgent`、`DurableTask`、`DurableGateway`、`DurableHttpGateway`、`EmbeddedDurable`、`DurableWakeup` |
| `spring-ai-alibaba-sandbox` | `agentscope-runtime-sandbox-core 1.0.2`（仅限 `runtime` 适配包） | 把 Python/Shell/文件/浏览器等沙箱工具转成 Spring AI `ToolCallback`，并通过后端无关 SPI 支持替换沙箱控制面 | SPI：`SandboxBackend`、`SandboxSession`、`SandboxType`、`SandboxToolSchema`、`SandboxToolDefinitions`、`McpSandboxTools`；适配：`runtime.RuntimeSandboxBackend` / `RuntimeSandboxSession`；回调：`ToolkitInit`（`getAllTools` 36 个工具；`getMcpTools` 负责 MCP）、`BaseSandboxAwareTool`、`SaaMCPTool` |
| 示例 | — | 混编 Handoffs、Durable 退款流程、离线 Refund 审核图 | `examples/agentscope/handoffs`、`examples/agentscope/durable`、`examples/graphengineering/AgentScopeRefundGraphExample.java` |
| 核心运行时 | — | 事件上下文、节点校验、任务检查点、条件恢复、分布式解析 | `NodeExecutor`、`RunnableConfig`、`BaseCheckpointSaver`、`KeyValueExecutionLease`、`Node` |

### 5.3 十个关键设计决策

| 编号 | 设计决策 | 解决的问题 | 代价与边界 |
|---|---|---|---|
| **D1** | **包装原生 Agent，不重写循环**：`AgentScopeAgent.from(agent)` 借用实例；`fromBuilder(builder)` 只构建一个 `ReActAgent`，由包装器 `close()`；`HarnessAgent` 通过可选内部类延迟加载 | 避免两套 Agent 循环语义漂移；旧版 1.x 在每次 `apply()` 中都从共享 `ReActAgent.Builder` 重建实例（源码可见），新版改为一次构建，降低并发/可变 builder 风险；保持 Harness 可选依赖隔离 | 需要跟踪 AgentScope 2.x API；Harness 是可选依赖，运行时需确保其存在 |
| **D2** | **历史所有权显式化**：默认 Graph 管理（每次随机临时 session，结束清理）；`agentManagedHistory(true)` + `AgentStateStore` 由 AgentScope 管理；无身份时按单次隔离；会话地址 `saa-<base64url(threadId)>.<base64url(namespace)>` | 解决“两套状态都存历史导致重复/串租户”的核心风险；支持连续对话与多租户隔离 | 1.x 旧地址 `threadId_agentName` 与新地址不同，需 `LegacyStateLoader` 迁移；默认不自动认领旧会话 |
| **D3** | **输入/输出契约化**：`inputKey`/`inputMapper` 显式选择输入；`instruction` 仅本次推理、不写回；`outputKey` 默认业务副本；`outputType`/`outputMapper` 类型化输出；`publishMessages(false)` 支持私有中间结果 | 把“节点外部契约”与“模型上下文”解耦；分类/审核节点不污染父图 `messages` | 类型解码失败会显式失败；`publishMessages=false` 时必须指定独立 `outputKey` |
| **D4** | **有序消息部件双向转换**：角色、messageId、metadata、`TextPart/ReasoningPart/ToolCallPart/ToolResultPart/MediaPart` 与 AgentScope `ContentBlock` 一一映射；支持图片/音频/视频 URL 与 Base64 | 避免只转纯文本导致推理/工具调用/多模态丢失；保证工具调用 ID 与顺序可配对 | 损坏参数和不支持媒体类型会显式抛错，不做静默降级；依赖 Spring AI 2.x 的 part 模型 |
| **D5** | **单订阅事件桥接 + 工具参数时序修正**：只订阅一次原生 `AgentRun.stream()`；文本/思考增量 -> `AGENT_MODEL_STREAMING`，模型结束 -> `AGENT_MODEL_FINISHED`，工具结果 -> `AGENT_TOOL_FINISHED`；当模型只提供解析后的工具参数时，延迟到下一工具/回合边界从原生历史按调用 ID 取回，确保“参数先于结果” | 保证前端 SSE/Studio 看到正确的事件顺序；避免重复订阅导致双倍模型调用 | 事件映射需持续跟进 AgentScope 2.x/2.1 event 模型；两类事件系统并存有双重观测成本 |
| **D6** | **工具状态按调用隔离、按时提交**：`AgentScopeToolState` 每次参数注入给独立快照 + 独立写入区；下一轮 `ModelCallStartEvent` 作为 barrier；同键冲突默认报错，可用 `toolReducer` 声明合并；禁止写 `messages`、`outputKey`、`_agentscope_*`、路由 selection key | 防止并行工具互相看到半成品；防止工具通过改快照越权修改父图；成功后才提交增量 | 工具写同一键必须有归约函数；失败/取消/暂停不提交工具更新，外部副作用需业务幂等 |
| **D7** | **Routing 策略复用**：`AgentScopeRoutingAgent extends FlowAgent`，注册 `AGENT_SCOPE_ROUTING` 策略；复用 `TransparentNode`、`addSubAgentNode`、Hook、键策略；只有路由/合并节点改用 AgentScope `Model`；路由输出清除旧分支结果与未选中输入（`MARK_FOR_REMOVAL`）；单分支不重复合成 | 避免重做一套 Routing 图；避免 checkpoint 复用上一轮分支输出；降低 token 成本 | 每个分支必须有唯一 `outputKey`；路由决策中的 Agent 名不得重复且必须属于已注册分支（`distinct()` 校验 + 有效分支校验）；依赖 AgentScope structured output（`ReActAgent.call(msgs, Class)`） |
| **D8** | **结果判定与暂停/取消语义**：必须恰好一个 `AgentResultEvent`，`outcome` 为 `COMPLETED`（反射兼容 2.0/2.1）；只接受 `MODEL_STOP/STRUCTURED_OUTPUT/TOOL_RETURN_DIRECT`；`SUSPENDED`/`TOOL_SUSPENDED`/`PERMISSION_ASKING` 等转 `InterruptionMetadata` + `GraphResponse.done(paused)`，不发布结果、阻止下游 | 防止“未完成/拒绝/暂停”被当成正常答案；对齐 SAA 人工介入与恢复机制 | 取消只作用于当前运行句柄；原生节点不保证跨进程恢复、自动唤醒、外部操作恰好一次 |
| **D9** | **Durable 任务节点与沙箱工具**：`DurableAgent` 把服务端 Turn 映射为 Graph 节点，`DurableTask` 存替换通道，`DurableTask.applied` 与 output 在同一次 Graph 更新写入；`NodePause` + `InterruptionMetadata` 暂停等待；`DurableWakeup` 推进完结 Turn；`ToolkitInit` 提供 Python/Shell/FS/Browser 等 36 个工具，MCP 工具由 `getMcpTools` 提供；沙箱通过 `SandboxBackend`/`SandboxSession` SPI 解耦，默认适配 `RuntimeSandboxBackend`（agentscope-runtime-sandbox-core 1.0.2） | 解决跨进程等待审批/外部回执的恢复；在 Docker 隔离环境执行危险工具；SPI 隔离运行时代码，便于切换远程控制面或 AgentScope 2.x harness sandbox | Durable 需要 `checkpointSaver` + `taskCheckpoints(true)` + `supportsIndependentResume()`；Embedded beta2 Runtime 与 Spring AI 的 networknt 版本冲突；Sandbox 使用独立制品 `agentscope-runtime-sandbox-core 1.0.2`，与 starter 的 `agentscope-core 2.0.5` 分属不同版本线 |
| **D10** | **依赖隔离与兼容策略**：`agentscope-harness` 设为 optional，避免 ReAct-only 路径加载 Harness；2.1 的 `AgentRun.outcome()` 通过反射调用保持 2.0 二进制兼容；Durable 拆为独立 starter | 控制依赖面与版本升级影响面；允许不同使用强度选不同依赖 | 仍需面对 victools/networknt 冲突与 `2.1.0.2-SNAPSHOT` 未定版；需要对 BOM/依赖收敛做治理 |

#### 5.3.1 设计映射到源码

- 包装与历史所有权：[AgentScopeAgent.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeAgent.java)
- 单次调用桥接与事件修正：[AgentScopeRun.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeRun.java)
- 输入选择：[AgentScopeInput.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeInput.java)
- 消息部件转换：[AgentScopeMessageUtils.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeMessageUtils.java)
- 工具状态隔离/提交：[AgentScopeToolState.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeToolState.java)
- 路由节点与策略：[AgentScopeRoutingNode.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/flow/AgentScopeRoutingNode.java)、[AgentScopeRoutingGraphBuildingStrategy.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/flow/AgentScopeRoutingGraphBuildingStrategy.java)
- Durable 节点：[DurableAgent.java](../spring-boot-starters/spring-ai-alibaba-starter-durable/src/main/java/com/alibaba/cloud/ai/agent/durable/DurableAgent.java)、[DurableTask.java](../spring-boot-starters/spring-ai-alibaba-starter-durable/src/main/java/com/alibaba/cloud/ai/agent/durable/DurableTask.java)
- 沙箱工具与 SPI：[ToolkitInit.java](../spring-ai-alibaba-sandbox/src/main/java/com/alibaba/cloud/ai/sandbox/ToolkitInit.java)、[SandboxBackend.java](../spring-ai-alibaba-sandbox/src/main/java/com/alibaba/cloud/ai/sandbox/spi/SandboxBackend.java)、[SandboxSession.java](../spring-ai-alibaba-sandbox/src/main/java/com/alibaba/cloud/ai/sandbox/spi/SandboxSession.java)、[RuntimeSandboxBackend.java](../spring-ai-alibaba-sandbox/src/main/java/com/alibaba/cloud/ai/sandbox/runtime/RuntimeSandboxBackend.java)、[SandboxToolDefinitions.java](../spring-ai-alibaba-sandbox/src/main/java/com/alibaba/cloud/ai/sandbox/spi/SandboxToolDefinitions.java)
- 官方契约测试：[AgentScopeContractTest.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/test/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeContractTest.java)、[AgentScopeNativeTest.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/test/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeNativeTest.java)
- 设计说明：[starter README](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/README.md)、[Durable README](../spring-boot-starters/spring-ai-alibaba-starter-durable/README.md)、[Graph Engineering](./graph-engineering.md)

### 5.4 与主流框架的集成方式对比

| 框架/组合 | 外部/原生 Agent 接入方式 | 状态归属 | 暂停/恢复 | 评价 |
|---|---|---|---|---|
| **SAA × AgentScope** | `BaseAgent`/`Node` 适配器；AgentScope 原生 Agent 可直接 `asNode()` | 显式：Graph 或 AgentScope；临时 session 自动清理 | `InterruptionMetadata` + task checkpoints；Durable Turn 节点 | 控制面复用、执行面可换；边界定义最清晰，但需要自行管理版本兼容 |
| **LangGraph** | 子图、`RemoteGraph`、自定义节点包装；`create_agent` 作节点 | Checkpoint 在 graph 侧；跨线程 Store | `interrupt()`/`Command(resume)`；平台 durable | 机制成熟；但异构 Agent 适配多为用户自定义 |
| **MAF** | Workflows 节点 + Agents；Harness Agent；A2A | AgentSession + Workflow state；Durable Extension | Durable Task / Azure Functions | .NET 生态覆盖较完整；与 SAA/AgentScope 同类思路的不同生态实现 |
| **Google ADK** | `AgentTool`、子 Agent、A2A；Workflow Runtime | Session/State/Memory Services | 工具确认 + workflow HITL；Agent Runtime | GCP 完善；跨框架适配依赖 A2A/自定义 |
| **OpenAI Agents SDK** | handoffs、`agent.as_tool()`、sandbox agents | Sessions（可选）；无原生 checkpoint | HITL/guardrails；durable 外接 | 轻量；复杂状态/恢复需要外置引擎 |
| **AgentScope Java 2.x 独立** | Subagent spawn/send、Plan、Workspace；可挂外部任务 | AgentStateStore + DistributedBackend | Durable beta；Permission/Suspend | Harness 覆盖面广；缺显式图控制面，适合与 SAA 组合 |
| **Claude Agent SDK** | 子 Agent（独立上下文、并行） | 本地 JSONL / SessionStore | 权限暂停 / 会话恢复；无 graph | 强权限与压缩；不适合可审计的复杂业务图 |

### 5.5 评价：优势、风险与改进建议

#### 优势（值得复用）

1. **控制面与执行面的边界清晰**：Graph 负责路由、状态、检查点、HITL、流式；AgentScope 负责 Agent 循环与 Harness。  
2. **把“状态所有权”当成一等设计问题**：Default Graph-managed / native-managed / per-call 三分法，直接针对双框架最容易出错的“历史重复与租户串扰”。  
3. **把工具副作用当成事务边界**：工具参数注入有快照、写入有隔离、轮次有 barrier、成功才提交，这是企业级 Agent 的关键安全设计。  
4. **Routing 复用而非重写**：只替换 Model 驱动节点，完整保留框架的路由图、Hook、键策略与分支语义。  
5. **用 Durable 补齐“跨进程等待”**：把审批/回执从“节点内部轮询”提升为可持久任务，和 SAA 检查点语义对齐。  
6. **有契约测试意识**：`AgentScopeContractTest` 覆盖角色/ID/部件/媒体、流式单订阅、暂停不发布、临时会话清理、并行工具隔离；`AgentScopeNativeTest` 覆盖迁移、并发 handoff 隔离、工具参数事件时序、同批次工具 reducer 冲突与归约等。

#### 风险清单

| 风险 | 证据（A/B） | 影响 | 缓解 |
|---|---|---|---|
| **依赖冲突：victools 4.38 vs Spring AI 2.1 的 5.0** | starter README 明确描述；示例采用显式 `ToolDefinition.inputSchema` + `StateAwareToolCallback` | 双方自动 Schema 生成器无法同时使用 | 避免依赖自动生成；考虑 classloader 隔离/独立进程；在 BOM 中明确版本策略 |
| **依赖冲突：networknt 2.0.0（Durable beta2）vs 3.0.1（Spring AI 结构化输出）** | durable README 明确描述 | 同进程无法同时使用结构化输出校验器与嵌入 Runtime | 生产优先 Durable HTTP 网关；Embedded 仅隔离 JVM；版本升级跟进 |
| **AgentScope 2.0.x 与 2.1.0-beta2 API 漂移** | `AgentScopeRun` 用反射读 `AgentRun.outcome()`；README 说明 2.1 特性 | 升级/降级可能运行时失败；行为差异 | 锁定版本；CI 跑 contract/native tests；2.1 GA 后移除反射并升级 |
| **Sandbox Runtime 1.0.2 与 starter core 2.0.5 分属不同版本线**（判断） | `spring-ai-alibaba-sandbox/pom.xml` 固定 `agentscope-runtime-sandbox-core 1.0.2`；starter 使用 `agentscope-core 2.0.5`；README 说明当前为 Docker 后端，不是通用远程 K8s 控制面。**根因（已核实）**：`agentscope-runtime-java` 制品线在 Maven Central 上只有 1.0.2（2026-01-19 发布），仓库最新 tag 为 v1.0.2（2026-01-12）、最近提交 2026-05-07；AgentScope Java 2.x 的沙箱能力已迁入 `agentscope-harness` 的 `io.agentscope.harness.agent.sandbox` 包与 `agentscope-extensions-sandbox`（2.x 版本，含 Kubernetes/AgentRun/Daytona/E2B 后端） | 沙箱能力与 AgentScope 2.x 主线不同步；默认适配仍绑定旧 Runtime 1.0.2 API，无法直接获得 2.x Harness 的沙箱租约/状态/后端能力 | **已缓解（P1）**：工具回调已改为只依赖 `SandboxBackend`/`SandboxSession` SPI，`RuntimeSandboxBackend` 是唯一接触 `io.agentscope.runtime.*` 的适配类；后续切换 2.x harness sandbox 或远程控制面只需新增适配实现。POC 中仍需验证 SPI 映射与状态语义 |
| **双状态存储与迁移复杂度** | `AgentStateStore` + Graph checkpoint；`saa-` 地址；`LegacyStateLoader`；README 迁移章节 | 会话丢失/重复/租户串扰；升级需人工迁移 | 建立状态归属规范；提供迁移工具/巡检；租户线程标识强制校验 |
| **2.1.0.2-SNAPSHOT + Boot 4.2/Spring AI 2.1** | 根 `pom.xml` `revision`；README 版本说明 | 生产可用性依赖 snapshot；升级节奏受上游牵引 | 生产 pin GA 版本（如 v2.1.0.1 或后续 GA）；建立升级门禁 |
| **双事件系统与观测语义** | SAA `StreamingOutput/RunEvent` vs AgentScope 28 类 `AgentEvent`；`AgentScopeRun` 适配 | 观测口径不一致、span 重复/缺失 | 统一 OTel span 模型与事件映射表；评估 ModelEvents/RunEvent 重复上报 |
| **外部副作用恰好一次不在保证范围** | README 明确说明原生节点不保证跨进程恢复/外部操作 | 重复扣款/重复调用风险 | 业务幂等键；Durable/审批流；操作日志与补偿 |
| **Harness 复杂度与团队技能** | 组件多，Permission/Workspace/Skills/Sandbox 需专门运维 | 上线慢、排障难 | 先启用最小闭环（ReAct + Graph），按需逐层打开；提供 runbook |

#### 改进建议（按优先级）

| 优先级 | 建议 | 理由/验收 |
|---|---|---|
| **P0** | 发布官方“兼容矩阵 + 依赖治理指南”：明确 AgentScope core/harness/durable/sandbox runtime 与 SAA/Spring AI/Boot 的组合、冲突与推荐部署形态 | 当前 README 已有一手信息，但缺少单页矩阵；纳入 CI 检查依赖冲突 |
| **P0** | 将 `AgentScopeContractTest`/`AgentScopeNativeTest` 纳入升级门禁，并补充“版本升级矩阵”CI job（2.0.5 / 2.1.0-beta2 双跑） | 防止反射兼容与事件模型漂移回归 |
| **P0** | 明确状态归属默认策略与迁移工具：`Graph` vs `AgentStateStore`；提供会话检查/清理/租户校验命令；将 `LegacyStateLoader` 流程脚本化 | 直接降低双框架最大风险 |
| **P1** | **已完成（v1）** 沙箱层解耦：新增 `SandboxBackend`/`SandboxSession` SPI 与 `RuntimeSandboxBackend` 适配，工具回调不再直接依赖 `io.agentscope.runtime.*`；新增 `SandboxToolDefinitions` 锁定 36 个工具元数据，并覆盖 MCP/参数透传单测。**待办**：实现 AgentScope 2.x harness sandbox 适配器与远程控制面适配器，并在 POC 中验证状态/租约语义 | `Spring AI Alibaba Sandbox` README 已说明 1.0.2 是旧 Runtime 线最终版与 SPI 迁移点；测试 10 项通过 |
| **P1** | 统一可观测性：定义 AgentScope `AgentEvent` -> SAA typed event -> OTel GenAI span 的映射；避免 ModelEvents/RunEvent 重复上报 | 满足企业审计与成本核算 |
| **P1** | 将 Durable 的 HTTP 模式设为生产推荐、Embedded 模式限定在隔离 JVM；补充幂等/冲突/重试示例 | 既符合 README 现有建议，也降低校验器冲突风险 |
| **P2** | 抽一层“外部 Agent 适配器 SPI”（如 `ExternalAgentAdapter`）并沉淀 conformance suite，未来可接 LangChain4j/ADK/A2A 等 | 让“控制面复用、执行面可换”成为产品能力，而非一次性适配 |
| **P2** | 性能与成本基线：为 AgentScope 节点补充 token/上下文占用、流式时延、工具事件开销的基准测试 | 支撑企业容量规划；避免只凭功能选择 |

---

## 6. 选型建议与落地路线

### 6.1 六条决策原则

1. **按失败模式选型，不按功能清单选型**：先问“线上最怕什么”（卡死、重复扣款、跨租户泄露、无法审计、工具失控），再看框架有没有对应机制。  
2. **默认单 Agent，必要时才上 Graph**：SAA `docs/graph-engineering.md` 也强调“Use a Loop First”；只有当路由、并行、独立审查、跨框架/远程 Agent 成为硬需求时才引入图。  
3. **控制面与执行面分开评估**：控制面考 `Graph/Checkpoint/HITL/权限/A2A/流式`；执行面考 `Harness/Workspace/Sandbox/Memory/Skills/Subagent`。不要因为一个框架两端都有就默认它两端都强。  
4. **状态所有权必须先定协议**：Graph 状态、框架内状态、外部 Durable 状态、业务库副作用，四者边界不清晰，组合框架必然踩坑。  
5. **对 Beta 能力做“带退出策略的下注”**：Durable、agentic、Harness 等 beta 能力需要单独开关、版本锁定、回退路径与灰度。  
6. **先做 walking skeleton，再做选型结论**：用同一个业务场景跑通“暂停 -> 恢复 -> 取消 -> 权限拒绝 -> 并行工具”的闭环，比看十篇对比文章更有价值。

### 6.2 按组织画像推荐

| 组织画像 | 推荐组合 | 说明 |
|---|---|---|
| Java/Spring 企业，已有 Spring Boot 平台 | **SAA Graph + ReactAgent**；需要 Harness 再叠加 **AgentScope starter** | 最小化依赖；按需引入 AgentScope，避免一开始就承担全部复杂度 |
| Java 企业，重多租户长运行/Sandbox/Skills | **AgentScope Java 2.x Harness**；控制流复杂时以 **SAA Graph 为上层** | 若已有图控制面，直接选择 SAA × AgentScope 组合 |
| 已有 Python 数据/算法平台 | **LangGraph**（复杂可控）或 **OpenAI Agents SDK**（轻量） | 接受多语言治理成本；Java 侧通过 A2A 或服务接口对接 |
| .NET/Azure 组织 | **Microsoft Agent Framework** | Durable Extension 与 Foundry 生态优势明显 |
| GCP/Gemini/语音组织 | **Google ADK** | 多语言 SDK 可选；注意云依赖 |
| 需要快速验证多角色协作 | **CrewAI** 或 **OpenAI Agents SDK** | 明确“原型”边界，上生产前补持久化/审计/成本上限 |
| 强调类型安全与低 lock-in 的 Python 服务 | **PydanticAI** | 需自建权限/角色/审计的治理层 |

### 6.3 90 天落地路线（以 SAA × AgentScope 为例）

| 阶段 | 目标 | 关键交付/验收 |
|---|---|---|
| **第 1–2 周：基线** | 锁定版本与决策矩阵 | `2.1.0.1` 或后续 GA + AgentScope 2.0.5；产出依赖冲突清单、状态归属协议、成功指标 |
| **第 3–6 周：Walking Skeleton** | 用一个小闭环跑通控制面与执行面 | 同一 Graph 中混合 Spring AI `ReactAgent` 与 `AgentScopeAgent`；验证流式事件顺序、工具调用配对、输入输出契约 |
| **第 7–10 周：可靠性** | 验证失败与恢复语义 | Checkpoint 中断/继续、`InterruptionMetadata` 暂停/恢复、工具并行冲突 reducer、取消语义、租户隔离测试 |
| **第 11–12 周：生产化** | 安全、观测、Durable | 权限策略默认值、Sandbox 隔离、OTel/Studio 事件映射、Durable HTTP 审批/回执、成本/延迟基线 |
| **第 13 周：决策评审** | 判断是否扩大范围并形成复评计划 | 形成决议：哪些能力 GA 使用、哪些 beta 灰度、升级触发点与 owner |

### 6.4 反模式（务必避免）

- **把框架当架构**：用了 LangGraph/StateGraph 并不等于有良好的状态设计与恢复语义。  
- **用 Star 数做技术选型**：生态热度 ≠ 生产能力；尤其忽略 Java 组织约束、许可、合规、团队技能。  
- **在同一个进程里同时打开两份自动 Schema 生成器**：AgentScope 2.x 与 Spring AI 2.1 的 victools 冲突就是典型反例。  
- **双写历史不设边界**：Graph `messages` 与 AgentScope 历史同时维护，却不声明归属，必然出现重复或串扰。  
- **把工具副作用当作可回滚状态**：图状态可以回滚，银行扣款/外部 API 不能；必须业务幂等 + Durable/审计。  
- **用 Beta 能力做不可逆的核心链路**：Durable/agentic/Harness beta 必须有回退路径与升级门禁。  
- **先画大图再验证**：先做最小闭环，再逐层开启 Sandbox/Skills/多租户。  

---

## 7. 趋势展望（2026–2027）

1. **“Graph + Harness + Durable”继续收敛**：图运行时、工程化 Harness、持久任务将从“多个框架的拼装”变成“同类框架的标配能力”。  
2. **Workspace/Sandbox 成为 Agent 的“操作系统层”**：AgentScope Workspace、MAF shell execution、OpenAI sandbox agents、Claude 文件/Shell/MCP，说明“隔离执行 + 持久工作区”正在成为基础设施。  
3. **上下文工程从技巧变为框架能力**：结构化压缩、工具结果落盘、长期记忆蒸馏、权限化工具选择，将直接影响 Agent 的可靠性与成本。  
4. **互操作协议标准化**：MCP、A2A、AG-UI、OpenTelemetry GenAI 语义约定会持续扩大；跨框架编排（如 SAA × AgentScope）会成为企业混合技术栈的常态。  
5. **Java/Spring 生态加速**：SAA 2.1（Spring AI 2.1 / Boot 4.2）、AgentScope Java 2.0 GA、LangChain4j agentic、ADK Java、Embabel、LangGraph4j 都在同一年活跃；Java 企业不再需要“为了 Agent 迁到 Python”。  
6. **商业/合规分化**：托管平台（LangSmith、Foundry、Agent Runtime）与自托管框架并存；数据驻留、审计、租户隔离、许可条款将成为企业选型的硬门槛。  
7. **不确定项**：AgentScope 2.1 Durable 的稳定性、Spring AI Alibaba 2.1 的 GA 节奏、AgentScope Runtime 与 core 版本对齐、LangChain4j agentic 何时脱 beta，均会影响 2027 年的具体选型。

---

## 8. 方法论：资深架构师如何输出高质量调研报告

> 这一章回答“**作为一名资深架构师，如何才能输出该高质量的调研报告**”。核心观点：**高质量报告不是信息量最大，而是决策质量最高、证据最可追溯、不确定性最诚实。**

### 8.1 把“调研”定义成“决策支持”，不是百科

先写清四件事，再开始查资料：

1. **决策问题**：为谁、在什么时间窗、选什么、约束是什么。  
   - 示例：`为 X 团队在 3 个月内选择 Java Agent 框架，满足审计/中断恢复/多租户/低成本运维`。
2. **决策者与读者**：CTO 看结论与风险；架构师看对比矩阵；工程师看接入与局限；运维看部署/安全/成本。  
3. **成功标准**：不只是“功能齐”，还包括上线周期、故障恢复、升级成本、排障效率、许可合规。  
4. **不做什么（Non-goals）**：不评测模型质量、不做全栈基准、不替业务做产品设计。  

**做法的价值**：避免报告写成“框架功能大全”，也避免所有框架都“看起来不错”。

### 8.2 先搭坐标系，再看厂商材料

**顺序很重要**：先根据真实生产失败模式定义维度与权重，再去读文档；否则会被厂商的术语与亮点牵着走。

- 从生产失败模式反推维度：卡死（状态/恢复）、串租户（隔离/会话）、乱调工具（权限/HITL）、上下文爆掉（上下文工程）、重复副作用（Durable/幂等）、不可观测（OTel）、换不动（迁移/依赖）。  
- 明确**淘汰门槛（kill criteria）**：例如“不支持 Java 17/Spring Boot 4 直接淘汰”“无 checkpoint 直接淘汰”“无许可证/合规不可接受直接淘汰”。  
- 权重必须**场景化**：Java 企业给 Java 适配 10%，Python 团队就应调成 0；不要拿同一张权重表打天下。

### 8.3 同层比较，避免范畴错误

先把候选分成“控制面 / 执行面 / 集成面 / 产品化 Harness”几类，再在同一层内比较：

- 把 LangChain（集成层）与 LangGraph（编排层）并列比较，会得出错误结论；  
- 把 CrewAI（角色抽象）与 MAF Workflows（图运行时）并列比较，也会失真；  
- 把“框架组合”（SAA × AgentScope）与“单一框架”对比时，必须说明组合的治理成本，不能只算能力加分。

### 8.4 证据分级与可追溯

- 每个关键结论附：**证据、等级、版本/日期、链接/文件路径**。  
- 区分三类陈述：**事实（Fact） / 判断（Judgment） / 假设（Assumption）**。例如：
  - 事实：`AgentScopeRun` 用反射读取 `AgentRun.outcome()`，以兼容 2.0/2.1（源码可见）。
  - 判断：Durable 的 HTTP 模式更适合生产（基于 README 与依赖冲突推断）。
  - 假设：业务方可接受跨进程恢复后人工补偿；需 POC 验证。  
- 对厂商材料保持“来源意识”：官方博客可支撑设计意图，但“最强/最全”类表述需要源码或测试交叉验证；第三方对比文章需标注其评测时间与版本。

### 8.5 用可复现验证替代“看 Demo”

建议三级验证：

| 级别 | 时长 | 验证内容 | 产出 |
|---|---|---|---|
| **Smoke** | 0.5 天 | 模型接入、工具调用、流式输出、基本错误 | 能否跑通；环境/依赖问题清单 |
| **Spike** | 1–3 天 | 同一业务场景（如客服 handoff/退款审批）在 2–3 个候选上实现：中断/恢复、取消、并行工具、权限拒绝、checkpoint 恢复 | 对照表 + 失败录屏/日志 + 依赖冲突记录 |
| **Production-like** | 1–2 周 | 并发/长会话/崩溃重启/升级/租户隔离/成本与延迟 | 容量与风险基线；是否满足 SLA |

**关键指标建议**：恢复成功率、平均恢复时间、工具事件顺序正确率、上下文 token 峰值、单任务成本、权限拒绝覆盖率、升级回归通过率、排障所需信息完整率。

### 8.6 评分要“可解释、可敏感”，不要“伪精确”

- 评分表必须给出**每项分数的理由**（一行为什么给 4 而不是 5）。  
- 做**敏感性分析**：权重变化 10–20% 后排名是否翻转？如果翻转，说明结论依赖假设，应在报告中明示。  
- 分数不是排名：先过 kill criteria，再用加权分排序；最后用“场景适配”人工修正。  
- 不要用单一总分掩盖结构性差异（例如“SAA × AgentScope 高分但生态成熟度低”必须单独提示）。

### 8.7 报告结构：先 BLUF，再分层展开

推荐结构（本报告基本按此组织，另含 §7 趋势展望）：

1. **一页执行摘要（BLUF）**：结论、5 个发现、选型速查表；给决策者 10 分钟读完。  
2. **背景与方法**：问题、范围、证据口径、权重。  
3. **市场全景与流派**：建立坐标系，避免跨层比较。  
4. **框架画像**：每个框架“定位-机制-优劣-适合”，控制篇幅。  
5. **横向矩阵 + 决策树 + 场景推荐**：让读者能自己代入。  
6. **深度案例**：结合本仓库的 SAA × AgentScope，展示“如何从设计推演风险与建议”。  
7. **风险/建议/路线**：带优先级、验收与退出策略。  
8. **方法论与附录**：版本快照、术语、参考资料。  

配套建议：面向高管的 1 页决策备忘录 + 面向工程的详细附录；必要时附“决策记录（ADR）”。

### 8.8 反方审查、预演与读者测试

- **Pre-mortem**：假设 6 个月后项目失败，最可能的原因是什么？（版本升级、依赖冲突、状态归属、成本、团队技能、合规）  
- **反方审查**：邀请一位不认同首选方案的同事，只给他证据与候选，让他尝试推翻结论；记录哪些反驳成立。  
- **读者测试**：把报告交给“没有上下文”的读者/模型，问 5–10 个真实问题：  
  - “如果你是 Java 团队，选什么？为什么？”  
  - “SAA × AgentScope 最大的风险是什么？”  
  - “哪些结论是事实，哪些是判断？”  
  若读者答错或产生误解，回到相应章节修正，而不是责怪读者。

### 8.9 版本化与复评机制

- **绑定版本与日期**：报告必须写清本仓库 commit、依赖版本、第三方版本与数据快照日期；否则半年后无法复用。  
- **复评触发点**：首选框架 GA/breaking change、关键依赖冲突反复出现、成本超阈值、安全事件、替代方案出现、团队技能变化。  
- **Owner 与节奏**：指定报告 owner；每季度或触发式更新，而不是“一次性写完归档”。

### 8.10 高质量调研报告 20 项检查清单

- [ ] 决策问题、读者、时间窗、约束、非目标已写清  
- [ ] 候选范围与排除理由明确  
- [ ] 版本/日期/许可证/部署形态已锁定  
- [ ] 评估维度来自真实失败模式，权重有场景依据  
- [ ] 先定义淘汰门槛，再比较分数  
- [ ] 每个关键结论有 A/B 级证据与链接  
- [ ] 事实、判断、假设已区分  
- [ ] 同层比较，未把集成层/编排层/角色框架混比  
- [ ] 覆盖状态/恢复/取消/权限/隔离/成本/可观测  
- [ ] 有决策树与场景速查表，而非单一排名  
- [ ] 评分有理由、有敏感性分析或权重说明  
- [ ] 有 POC/Spike 验证计划与验收指标，不只看 Demo  
- [ ] 风险表含证据、影响与缓解；含依赖/版本/迁移风险  
- [ ] 推荐结论带条件、优先级、退出策略与回退方案  
- [ ] 给出 90 天落地路线与 owner  
- [ ] 结构 BLUF：一页摘要 + 主体 + 附录  
- [ ] 通过反方审查/Pre-mortem/读者测试  
- [ ] 明确复评触发点与报告有效期  
- [ ] 参考资料可访问、版本一致、无断章取义  
- [ ] 语言克制，不用“最强/唯一/必选”等绝对化措辞  

### 8.11 常见陷阱

| 陷阱 | 表现 | 纠正 |
|---|---|---|
| 星标驱动 | “Star 多就是好” | 星标只作生态信号，权重 ≤5%，并用版本/许可/维护活跃度交叉验证 |
| 功能清单驱动 | 只对比“有没有 X” | 改为“X 在什么失败场景下可靠？证据？” |
| 厂商材料驱动 | 直接复述官方博客 | 用源码/测试/PR 验证，标注厂商来源 |
| 版本混比 | GA 与 beta 混在一起打总分 | 拆开版本维度，明确“生产可用/实验性” |
| Demo 驱动 | 只看一个成功演示 | 用失败/取消/恢复/并发/租户隔离做验证 |
| 评分伪精确 | 4.37 分决定采购 | 分数用于排序与讨论，不替代门槛与场景判断 |
| 忽略组织约束 | 只看技术强弱 | 加入技能、合规、预算、迁移、运维成本 |
| 无退出策略 | 选错后换不动 | 报告必须写迁移与退出路径 |

---

## 附录 A：版本与数据快照（2026-12-21）

> GitHub 数据为 2026-12-21 API 查询快照，仅代表社区关注度，**不作为质量评分主要依据**。“—”表示本次未采用星标数据或未取到可靠快照。

| 项目 | 许可 | 最新版本/状态（公开信息） | Stars（约） | 备注 |
|---|---|---|---:|---|
| Spring AI Alibaba | Apache-2.0 | `v2.1.0.1`；`main` 为 `2.1.0.2-SNAPSHOT` | 11,274 | 本报告代码基线；Spring AI 2.1.0 / Boot 4.2.0 |
| AgentScope Java | Apache-2.0 | 2.0.0 GA（2026-07-10）；starter 默认 2.0.5；Durable 2.1.0-beta2 | 6,700 | 企业 Harness/沙箱/分布式状态 |
| AgentScope Python | Apache-2.0 | 2.x 线活跃 | 37,797 | AgentScope 生态母体 |
| LangGraph | MIT | 活跃 | 46,564 | Python/TS 图运行时 |
| OpenAI Agents SDK | MIT | 活跃 | 31,424 | Python/TS 轻量 SDK |
| Claude Agent SDK | 代码 MIT，受 Anthropic 商业条款约束 | 活跃 | — | Claude-only；编码/自主 Agent |
| Microsoft Agent Framework | MIT | 活跃（AutoGen/SK 后继） | — | .NET/Python/Go |
| Google ADK（Python） | Apache-2.0 | 活跃 | 22,748 | GCP/Gemini 生态 |
| Google ADK（Java） | Apache-2.0 | 活跃/相对年轻 | 1,822 | Java SDK |
| CrewAI | MIT | 活跃 | 62,093 | 角色驱动 |
| PydanticAI | MIT | 活跃 | 21,830 | 类型安全 |
| LangChain4j | Apache-2.0 | 1.22.0；agentic beta32 | 13,535 | Java 集成/agentic beta |
| LangChain | MIT | 活跃 | 151,002 | 集成层母体 |
| Mastra | 需核验（API 显示 NOASSERTION） | 活跃 | 30,308 | TS 全栈；未深度评测 |
| Embabel | Apache-2.0 | 1.5.3 | — | Java 21/Boot 4.1；目标驱动规划 |
| LangGraph4j | 开源（见仓库） | 1.8 LTS / 1.9.7 experimental | — | Java 图编排实验 |

**代码基线补充**：`git log -1` 为 `9e9d9b076 test(graph): wait for demand before checking ANY_OF cancellation (#5235)`；本仓库根 `pom.xml` 的 `revision` 为 `2.1.0.2-SNAPSHOT`；`spring-ai-alibaba-starter-agentscope` 默认 `agentscope.version=2.0.5`；`spring-ai-alibaba-sandbox` 固定 `agentscope-runtime.version=1.0.2`；`spring-ai-alibaba-starter-durable` 使用 `agentscope.durable.version=2.1.0-beta2`。

---

## 附录 B：术语表

| 术语 | 含义（本报告口径） |
|---|---|
| Agent Loop / ReAct | 模型推理 -> 工具调用 -> 观察结果 -> 继续推理的循环 |
| Harness | 在 Agent 循环外提供工程化能力的一层：Workspace、Memory、Context、Permission、Sandbox、Subagent、Skills 等 |
| Graph Engineering | 用显式节点/边/状态/路由编排多个 Agent 或确定性步骤的工程方法 |
| Checkpoint | 图中某一执行步的可恢复状态快照，用于继续、回放或时间旅行 |
| Task Checkpoint | 针对任务节点（如 Durable 等待/恢复）专门持久化的任务状态 |
| HITL | Human-in-the-Loop，人工审批/确认/干预 |
| Handoff | 将一个 Agent 的对话或任务转交给另一个 Agent 的模式 |
| Durable Task | 可跨进程暂停、恢复、查询的外部任务/Turn 抽象 |
| Workspace | Agent 的持久工作区，包含静态定义（AGENTS/Skills）与运行时资产（会话/记忆/任务） |
| Sandbox | 隔离执行工具/代码的运行时环境（Docker/K8s/E2B 等） |
| A2A | Agent-to-Agent 协议，跨服务/跨框架 Agent 通信 |
| MCP | Model Context Protocol，模型与工具/资源连接协议 |
| AG-UI | Agent-UI 事件协议，面向前端渲染 Agent 流式事件 |
| PermissionEngine | AgentScope 的工具权限三态引擎：allow / require approval / deny |
| Middleware | AgentScope 的扩展机制：onAgent/onReasoning/onActing/onModelCall/onSystemPrompt |
| Compaction | 上下文压缩/摘要，在窗口限制内保留关键信息 |
| InterruptionMetadata | SAA 的中断/暂停元数据，用于人工介入与恢复 |
| MessageIdStrategy | SAA 按消息 ID 合并消息的策略，避免追加重复 |

---

## 附录 C：参考资料

### 本仓库（A 级证据）

- [Spring AI Alibaba 仓库](https://github.com/alibaba/spring-ai-alibaba)
- [Graph Engineering with Spring AI Alibaba](./graph-engineering.md)
- [AgentScope Starter README](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/README.md)
- [Durable Starter README](../spring-boot-starters/spring-ai-alibaba-starter-durable/README.md)
- [Sandbox README](../spring-ai-alibaba-sandbox/README.md)
- [AgentScopeAgent.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeAgent.java)
- [AgentScopeRun.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeRun.java)
- [AgentScopeToolState.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/main/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeToolState.java)
- [AgentScopeContractTest.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/test/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeContractTest.java)
- [AgentScopeNativeTest.java](../spring-boot-starters/spring-ai-alibaba-starter-agentscope/src/test/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeNativeTest.java)
- PR/提交：`#5192 feat(graph): integrate AgentScope 2.x agents and Durable tasks`、`#5165`、`#5166`、`#5202`

### AgentScope（B 级，官方材料）

- [AgentScope Java 仓库](https://github.com/agentscope-ai/agentscope-java)
- [AgentScope 2.0 技术解析（中文博客）](https://github.com/agentscope-ai/agentscope-java/blob/main/docs/v2/zh/blogs/agentscope-v2-explained.md)
- [AgentScope Java Release Notes](https://github.com/agentscope-ai/agentscope-java/blob/main/docs/v2/en/docs/others/release-notes.md)
- [AgentScope Python 仓库](https://github.com/agentscope-ai/agentscope)

### 主流框架（官方材料）

- [LangGraph](https://github.com/langchain-ai/langgraph)
- [LangChain: The best AI agent frameworks in 2026](https://www.langchain.com/resources/ai-agent-frameworks)
- [OpenAI Agents SDK](https://github.com/openai/openai-agents-python)
- [Microsoft Agent Framework](https://github.com/microsoft/agent-framework)
- [Google ADK (Python)](https://github.com/google/adk-python)
- [Google ADK (Java)](https://github.com/google/adk-java)
- [CrewAI](https://github.com/crewAIInc/crewAI)
- [PydanticAI](https://github.com/pydantic/pydantic-ai)
- [LangChain4j Agents 文档](https://github.com/langchain4j/langchain4j/blob/main/docs/docs/tutorials/agents.md)
- [LangChain4j](https://github.com/langchain4j/langchain4j)

### 第三方横向对比（C 级）

- [Speakeasy: Choosing an agent framework in 2026](https://www.speakeasy.com/blog/ai-agent-framework-comparison)
- [howtodoinjava: Spring AI vs LangChain4j vs Embabel vs AgentScope Java](https://howtodoinjava.com/ai/java-ai-frameworks-compared/)
- [Arize: AI agent frameworks compared](https://arize.com/ai-agents/agent-frameworks/)
- [Splunk: Top Agent Frameworks To Use in 2026](https://www.splunk.com/en_us/blog/learn/agent-frameworks.html)

---

## 附录 D：事实 / 判断 / 假设清单

> 本附录用于评审与复评时快速定位“哪些结论是已核实事实，哪些是架构判断，哪些仍需 POC 验证”。所有条目均可回溯到正文对应章节与资料来源（附录 C）。

| 类别 | 条目 | 证据/来源 | 状态 |
|---|---|---|---|
| **事实（A）** | 本仓库 `main` 基线为 `9e9d9b076`，`revision=2.1.0.2-SNAPSHOT`；`agentscope.version=2.0.5`；`agentscope.durable.version=2.1.0-beta2`；`agentscope-runtime.version=1.0.2` | 根 `pom.xml`、各模块 `pom.xml` | 已核实 |
| **事实（A）** | `AgentScopeAgent` 支持 `from(agent)` 借用与 `fromBuilder(builder)` 单次构建；`close()` 关闭 owned agent | `AgentScopeAgent.java` | 已核实 |
| **事实（A）** | 历史所有权分为 Graph 管理 / AgentScope 管理 / 单次隔离；临时会话地址为 `saa-<base64url(threadId)>.<base64url(namespace)>` | `AgentScopeAgent.java`、starter README | 已核实 |
| **事实（A）** | `AgentScopeRun` 用反射读取 `AgentRun.outcome()` 以兼容 2.0/2.1；SUSPENDED/TOOL_SUSPENDED/PERMISSION_ASKING 等转为 `InterruptionMetadata` 暂停 | `AgentScopeRun.java` | 已核实 |
| **事实（A）** | `AgentScopeToolState` 每次调用隔离快照/写入区，下一轮 `ModelCallStartEvent` 汇总；同键冲突默认报错，可使用 `toolReducer` 归约 | `AgentScopeToolState.java`、`AgentScopeNativeTest` | 已核实 |
| **事实（A）** | `AgentScopeRoutingGraphBuildingStrategy` 校验路由分支 `outputKey` 唯一、未知 fallback 报错；`AgentScopeRoutingNode` 校验 Agent 名有效且不重复 | 策略与路由节点源码 | 已核实 |
| **事实（A）** | 仓库根 `pom.xml` modules 含 `spring-ai-alibaba-starter-agentscope` 与 `spring-ai-alibaba-starter-durable`；`spring-ai-alibaba-admin` 为独立 pom（无父 POM、未列入根 modules） | 根 `pom.xml`、`spring-ai-alibaba-admin/pom.xml` | 已核实 |
| **事实（A）** | SAA 框架未提供 `SupervisorAgent` 类；Supervisor 示例用 `ReactAgent` + `AgentTool` 实现（`FlowAgentEnum` 已声明 `SUPERVISOR` 枚举） | `flow/agent/` 目录、`examples/multiagent-patterns/supervisor` | 已核实 |
| **事实（A）** | `ToolkitInit.getAllTools(SandboxSession)` 汇总 36 个沙箱工具；MCP 工具通过 `ToolkitInit.getMcpTools`/`McpSandboxTools` 提供，不在 `getAllTools` 内；工具回调仅依赖 `SandboxSession` SPI，`RuntimeSandboxBackend` 是唯一运行时适配 | `ToolkitInit.java`、`spi/`、`runtime/` 源码与单测 | 已核实 |
| **事实（A）** | `spring-ai-alibaba-sandbox` 当前为 Docker 后端，README 明确不是通用远程 Kubernetes 沙箱控制面客户端 | `spring-ai-alibaba-sandbox/README.md` | 已核实 |
| **事实（B）** | AgentScope 2.x 采用 `ReActAgent` 推理内核 + `HarnessAgent` 工程化层；Harness 提供 Workspace、长期记忆、压缩、Subagent、PermissionEngine、Sandbox、Skills | AgentScope 2.0 官方博客与 Release Notes | 已核实 |
| **事实（B）** | 官方 README 明确记录 victools 4.38 vs 5.0、networknt 2.0.0 vs 3.0.1 两组依赖冲突及规避方式 | starter README、durable README | 已核实 |
| **事实（C）** | LangGraph 每步 checkpoint/time travel、interrupt/resume；MAF Durable Extension；ADK Workflow Runtime；PydanticAI durable 多引擎；Claude Agent SDK 权限模式与预算上限等 | Speakeasy、howtodoinjava、各官方文档 | 已核实（第三方校准） |
| **判断** | SAA × AgentScope 是“控制面与执行面分离”在 Java 生态的代表性组合，适合 Java/Spring 企业 | §4.2 评分与 §5 设计剖析 | 架构判断 |
| **判断** | Durable 的 HTTP 模式比 Embedded 模式更适合生产：可避开 networknt 校验器冲突、隔离 Runtime | durable README 建议 + 依赖分析 | 架构判断 |
| **判断** | 沙箱层使用独立 Runtime 1.0.2 与 starter core 2.0.5 分属不同版本线，存在接口/能力不同步风险 | 两个模块 `pom.xml` + README | 架构判断（需 POC 验证协同） |
| **假设** | AgentScope 2.1.0-beta2 的 Durable 在跨进程恢复场景下可满足业务幂等，但需业务幂等键与外部副作用补偿配合 | 尚未验证 | 待 POC 验证 |
| **假设** | 组织可接受 `2.1.0.2-SNAPSHOT` 开发线或等待后续 GA；升级节奏与上游一致 | 尚未验证 | 待组织确认 |
| **假设** | 团队可在 90 天内完成双框架状态归属、依赖治理、观测映射与 Durable 灰度 | 尚未验证 | 待 POC/路线评审 |
| **假设** | 评分权重（可控编排 20%、状态恢复 15% 等）符合目标组织；若场景不同需重新加权并做敏感性分析 | §1.4、§4.2、§8.6 | 需决策者确认 |

---

> **维护建议**：本报告绑定 2026-12-21 的版本快照。建议在 SAA 下一次 GA、AgentScope 2.1 GA、LangChain4j agentic 脱 beta、或依赖冲突发生重大变化时复评，并更新附录 A 的数据快照、附录 D 的假设状态与评分表的权重/分数理由。
