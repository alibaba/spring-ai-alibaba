---
title: "个人设备与执行位置"
description: "独立选择云端或设备上的模型步骤和文件工具。了解会话授权、版本、审批与设备离线时的行为。"
---

# 个人设备与执行位置

个人会话的**推理步骤和工具可以独立选择执行位置**。可以让云端 Pi 继续推理，只把某个文件操作交给电脑。也可以让电脑运行兼容的 Pi 模型步骤，工具仍在授权的云端环境执行。云端持续保存会话、版本、判断结果和执行进度，供 CLI 与 Web Chat 共同查看。

切换 `placement` 只影响同一会话的后续 Turn。要把历史带到另一个 App Server、Codex 或 Spring AI，请[审阅并导入上下文](../sdk/personal.md)。

> 使用设备推理前，确认平台和设备端的版本都支持 Pi 执行位置设置。先检查 `agentrt --help` 和 `agentrt placement`，以当前会话返回的可选项为准。

## 先选推理位置，再选工具位置

| Pi 模型步骤 | 文件工具 | 使用效果 |
| --- | --- | --- |
| 云端 | 云端 | 可以关掉所有客户端，工作继续在托管环境中运行 |
| 云端 | 本机 | 云端继续推理。只有指定的工具访问配对目录，本机离线时这一步等待 |
| 本机 | 云端 | 设备调用自己配置的模型服务。云端工具在平台授权的环境中执行，业务凭据留在平台 |
| 本机 | 本机 | 两步都依赖本机在线，云端仍保存会话并决定是否允许工具执行 |

表中的“本机”指运行设备进程的电脑，打开网页的手机无需承担推理。云端负责准备上下文、压缩历史和提交结果。设备可能访问远程模型服务。若要求整段会话只保存在自己的电脑上，选择[本地 App Server](../runtime/app-server.md)。

## 1. 配对目录并声明能力

用[个人账号登录 Gateway](quick-start.md)，选择个人命名空间与本人拥有的私有根会话。共享会话、子任务、免登录 LocalDev 和 API Key 不支持这项配置。远程 Gateway 使用 HTTPS，本机调试可用回环地址。

```bash
mkdir -p ./notes
agentrt device pair laptop --root ./notes
agentrt device list
agentrt new "Workspace review"
agentrt device run "$DEVICE_ID" --session "$SESSION_ID"
```

分别把配对和新建会话返回的 ID 赋给 `DEVICE_ID` 与 `SESSION_ID`。选择一个可分享的专用目录，不能是磁盘根目录或用户主目录。配对凭据保存在 `$AGENTRT_HOME/managed/devices/`。保持最后的进程在线，它以独立设备凭据连接原 Gateway。

| 启动选项 | 设备声明的能力 |
| --- | --- |
| 默认 | `read_file` 只读可见的 UTF-8 `.md` 和 `.txt` 常规文件，单个文件最多 64 KiB，不跟随链接 |
| `--allow-write` | 额外开放 `write_file`。仅允许在配对目录顶层新建同类文本文件，拒绝覆盖现有路径 |
| `--inference` | 使用本机的 `OPENAI_BASE_URL`、`OPENAI_API_KEY` 和兼容的 Pi 1.10.0 处理模型步骤。会话模型及状态版本仍由云端定义约束 |

`--inference` 会把推理所需的消息和工具描述交给设备及其配置的模型服务。设备返回模型决定和用量，云端负责校验及提交。模型密钥保留在本机。请先确认请求数据可以发送到该服务。

## 2. 审阅并修改路由

在另一终端读取当前配置。检查 `blockers`、已发布的 `availableTools`、目标设备上报的工具、模型服务地址及版本。只能选择双方都支持的工具。要把模型步骤交给设备，须同时满足 `portable` 和该设备的 `inference` 条件。

```bash
agentrt --session "$SESSION_ID" placement
agentrt --session "$SESSION_ID" placement tool read_file "$DEVICE_ID"
```

指定目标后先显示预览。检查 `current` 和 `next`，核对会话归属、工具和设备。会话须空闲、授权有效且目标设备在线。若存在阻断原因，先处理排队、运行或等待审批的任务。预览通过后，将本次输出的 `revision` 和 `digest` 分别赋给 `REV` 和 `DIGEST`。也可将输出中的 `apply` 参数直接追加到原命令。

```bash
agentrt --session "$SESSION_ID" placement tool read_file "$DEVICE_ID" --revision "$REV" --confirm "$DIGEST" --yes
```

若设备以 `--inference` 启动，可独立调整模型步骤。第一条命令预览配置。核对模型服务地址后，用新输出里的版本号和摘要更新变量，再执行第二条命令。

```bash
agentrt --session "$SESSION_ID" placement harness "$DEVICE_ID"
agentrt --session "$SESSION_ID" placement harness "$DEVICE_ID" --revision "$REV" --confirm "$DIGEST" --yes
```

把设备 ID 改为 `cloud` 可将单项切回云端。用 `agentrt --session "$SESSION_ID" placement cloud` 可预览同时切回所有项，适合原设备已离线的情况。两种操作均需要确认。若账号、会话、目标、目录或模型服务发生变化，请重新预览。应用也可调用 TypeScript SDK，在界面展示 `view` 并经用户确认后提交。

```ts
const session = cloud.open(sessionId);
const view = await session.placement();
await session.configurePlacement(view, { tools: { read_file: deviceId } }, requestId);
```

## 3. 核对审批与结果

设备上的文件操作逐次审批。核对工具、设备、路径和拟写入内容，再在 Web Chat 或 CLI 中批准或拒绝。

```bash
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" approve "$TURN_ID" "$INTERACTION_ID"
agentrt --session "$SESSION_ID" watch
```

结果按原调用回填，原 Turn 继续。**读取的文件内容会返回云端并可能进入模型上下文。** 设备保留执行回执。若无法确认上次写入是否成功，请先查证文件和执行记录。离线时云端不会改读其他目录，重新运行原设备进程后查看原任务状态。

已有 `agentrt new --device "$DEVICE_ID"` 会话仍可用 `agentrt device run "$DEVICE_ID"` 服务专用的只读 `device_read_file` 工具。这条入口与按会话选择执行位置的命令独立。停止设备进程或退出 CLI 不会解除配对。撤销时执行 `agentrt device revoke "$DEVICE_ID" --yes`，已提交的结果保留在原会话。
