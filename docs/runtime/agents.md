# 接入 Agent 开发框架与 Harness

使用 Spring AI 或 AgentScope 开发 Agent 时，可通过 Starter 接入 Runtime。使用 Pi 或 Codex 时，可让 App Server 运行 Harness，或从原 CLI 委派指定任务。开发者保留原有的模型、工具和业务逻辑。自建服务可以固定使用一种框架，独立扩容运行它的 Worker。

| 你要做的事 | 使用的接口 | 需要部署什么 |
| --- | --- | --- |
| 给 Java 应用接入持久执行 | Spring AI 或 AgentScope 的 Starter | 应用与 Runtime。Worker 可随应用启动，也可单独部署 |
| 让 Pi 或 Codex 的推理和工具步骤可恢复 | App Server 的 `server` 命令 | 本地服务启动受管 Worker |
| 从现有助手发出一个持久任务 | Pi 扩展或 Codex MCP | 运行助手，连接一个已提供目标 Agent 的 Runtime |
| 在应用里使用已发布的 Agent | Agent SDK 的 Session API | 客户端连接本地服务或 Cloud Agents Gateway |

**先区分身份。** 下文的 Starter 和 CLI 扩展直连自建 Runtime。用户令牌用于提交和查询，Worker 令牌用于认领执行，管理令牌用于配置。浏览器、编辑器以及委派插件只能持有授权范围内的用户凭据。Cloud Agents 使用平台登录和固定的 Pi Worker，用户只需选择已发布的 Agent。

[框架与 Harness 源码](../../harnesses/README.md) · [SDK 选择](../../sdk/README.md) · [App Server 运行方式](../zh/runtime/app-server.md) · [派发与认领](../zh/runtime/dispatch.md)

## Spring AI

从本仓库构建 `com.alibaba.agentrt:spring-ai-durable-starter:0.1.0`。在 Runtime 配置匹配的 Agent、版本和工具，为 Worker 授权对应的 Harness。下面的应用已声明名为 `orderChat` 的 ChatClient 和名为 `orderTools` 的工具 Bean。

```properties
agentrt.durable.endpoint=${RUNTIME_URL}
agentrt.durable.token=${RUNTIME_USER_TOKEN}
agentrt.durable.worker-token=${RUNTIME_WORKER_TOKEN}
agentrt.durable.agent-id=orders
agentrt.durable.version=1
agentrt.durable.clients=orderChat
agentrt.durable.tool-beans=orderTools
```

Starter 仅给列出的 Bean 加入 `DurableTurnAdvisor`。未列出的客户端继续原来的调用方式。用户请求只携带本次输入，系统指令和工具定义放在 Agent 版本中。

```java
var answer = orderChat.prompt().user(text)
    .advisors(a -> a.param(DurableTurnAdvisor.SESSION, sessionId)
                    .param(DurableTurnAdvisor.REQUEST, requestId))
    .call().content();
```

需要流式消费时使用 `.stream().content()`。通过 `DurableTurnAdvisor.RECEIPT` 传入 `Consumer<ManagedTurn>` 可先保存任务号。客户端超时后，使用相同会话、请求号和原始内容找回任务。业务进度可通过 `BUSINESS` 传入 JSON 对象。分开部署时，只在负责执行的进程配置 Worker 令牌、模型和工具。

## AgentScope Java

从本仓库的 `agentscope` Maven profile 构建 `com.alibaba.agentrt:agentscope-durable-starter:0.1.0`。设置 `agentrt.agentscope.endpoint`、`agent-id`、`version` 和 `token`，注入 `DurableScopeAgent`。执行端配置相同前缀的 `worker-token`、`workspace`，提供 Model，以及按需使用的 Toolkit 与 Middleware。Worker 使用 `agentscope-harness` 绑定。

```java
var session = durableScopeAgent.session(sessionId);
Mono<ManagedTurn> accepted = session.submit(userMessage, businessState);
```

传入一条只含一个文本块的用户消息。订阅返回的 Mono 即可受理，重试保留原始消息 ID。需要直接等待回复时，改用 `session.call(List.of(userMessage))`。只需要非 Spring 调用入口时，可引入 `agentscope-adapter`，通过 `new DurableScopeAgent(client, agentId, version)` 构造。模型边界提交的消息和工具结果可以恢复，中间件自己的状态需要显式保存。

## 受管 Pi 和 Codex

源码构建或解压发行包后，在根目录执行 `export PATH="$PWD/bin:$PATH"`，用 `agentrt --help` 检查 CLI 是否可用。检查 Node.js 版本、依赖和本机协议能力后，选择一组启动。正常推理请在服务进程配置 `OPENAI_BASE_URL`、`OPENAI_API_KEY` 和 `AGENTRT_MODEL`。

```sh
agentrt doctor --harness pi
agentrt server --harness pi --workspace ./project
```

Pi SDK 在 App Server 内执行，使用 Chat Completions。只授权需要使用的目录。工作区中的项目指引、模板和 Skill 参与模型输入，Shell 需要显式启用。先体验模拟模型时可运行 `agentrt serve --harness pi`。

```sh
agentrt doctor --harness codex
agentrt server --harness codex --workspace ./project
```

Codex 依赖已安装的 CLI、兼容的 app-server 动态工具协议和 Responses API。可用 `AGENTRT_CODEX_BIN` 指定可执行文件。App Server 拉起 Worker，Worker 调用 Codex 子进程。恢复时使用原生 Thread 和已持久化的工具回执。请为已有会话保留匹配的 CLI 版本。

两种方式都通过同一个 App Server 地址提交任务。依赖诊断通过后仍需用真实请求确认模型连通性。详见[能力边界](compatibility.md)。

## 在 Java 应用中执行工具

业务工具需要访问内网服务或 JVM 内的对象时，可让 Pi 或 Codex 继续推理，Java 应用只运行需要的工具。引入 `com.alibaba.agentrt:hands-sdk:0.1.0`，把工具定义的路由设为 `hands`，分配具有目标执行权限的专用令牌。在服务启动时注册工具，停机时关闭 Worker。

```java
var hands = new HandsWorker(endpoint, tokenSupplier, databasePath,
    workspaceId, manifest, Map.of("build", buildTool)).start();
```

`databasePath` 指向持久保留的本地回执库。使用 `job.executionId()` 作为外部业务操作的幂等键。工具已受理但结果丢失时，实现 `HandsWorker.Tool.recover` 通过原执行号查询。无法证实结果时保留待核实状态。用户凭据、模型服务凭据与工具执行令牌分别管理。

## 保留外层 CLI，委派选定任务

先启动目标服务。准备仅含 Runtime 用户令牌的独立文件，限制为当前用户可读写。避免向扩展传入包含全部角色凭据的 `local.env`。以下命令使用本机默认地址，也可通过 `--url` 指定目标 Runtime。

```sh
agentrt doctor --entry delegate --harness pi --token-file "$TOKEN_FILE"
agentrt install pi --token-file "$TOKEN_FILE" --agent default
# 使用 Codex 时选择下面的安装方式
agentrt install codex --token-file "$TOKEN_FILE" --agent default
```

重新打开助手。Pi 加载安装的扩展，Codex 加载注册的 MCP 服务。可使用 `agentrt_start`、`agentrt_follow_up`、`agentrt_status` 和 `agentrt_cancel`。保留提交请求号用于去重。宿主退出后，委派出去的任务仍在目标服务运行。外层 CLI 的推理和本地操作由原宿主管理。

```sh
agentrt delegated --token-file "$TOKEN_FILE"
agentrt delegated "$SESSION_ID" --token-file "$TOKEN_FILE"
```

也可在 Pi 输入 `/agentrt-tasks`，或从 MCP 资源中按会话读取任务。查回委派结果只需要原服务的访问权限，无需重放外层对话。
