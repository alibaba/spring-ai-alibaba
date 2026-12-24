---
title: "工具与执行环境"
description: "选择进程内工具、远程作业、设备回调或独立 Hands，并安全处理长时间等待。"
---

# 工具与执行环境

工具应放在能访问目标资源、并且拥有合适权限的环境里。Runtime 跟踪每次调用的意图、审批、等待和结果。是否独立部署执行器，由资源位置和隔离需求决定。

| 执行方式 | 谁执行 | 进程退出后怎么办 |
| --- | --- | --- |
| 本地回调 | Agent Worker 内的函数 | 从记录复用结果。函数本身无法从中间一行代码继续 |
| 已有远程服务 | Connector 提交，远程服务执行 | 通过作业句柄查询进展或接收回调 |
| 独立 Hands | 有环境权限的工具执行器 | 按工作区、目标和执行号找回原任务或回执 |
| 应用或设备回调 | 受信的应用或设备 | 保留等待条件，校验原调用标识和回传权限 |

![应用函数、远程服务、独立执行器和设备回调](/img/docs-3.0/tools-zh.svg)

## 让耗时工具异步完成

Agent 发出调用，Runtime 保存意图。审批通过后，下游接受作业并提供句柄。等待期间推理实例可以退出。下游返回结果后，Runtime 根据原来的调用关系唤醒 Turn，Harness 得到匹配的工具结果。已有远程服务能接单和查单时，可以直接使用 Connector。

**异步等待**解决等待期间的资源占用。**Brain–Hands 分离**解决推理和工具需要不同执行环境的问题。两者可以组合，也可以独立采用。

## 接入 Hands

仓库里的 [Agent 工具声明](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/examples/runtime/device-agent.json) 与 [Hands 配置](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/examples/runtime/hands.json) 通过 `workspace`、工具名和目标绑定。执行器必须用独立的 Hands 凭据连接，不应拿用户令牌代替。

```bash
export AGENTRT_URL=http://127.0.0.1:8100
export AGENTRT_HANDS_CONFIG="$PWD/examples/runtime/hands.json"
node workers/hands/dist/index.js
```

运行前在执行器环境中设置 `AGENTRT_HANDS_TOKEN`，核对配置中的 `root`、`subjects` 和 `state`，并确保服务端已配置匹配的 Agent 和目标。保留状态目录便于重启后核对执行回执。托管平台的个人电脑使用[设备配对](../cloud/devices.md)。

## 在 Java 应用中执行工具

当推理由 Pi 或 Codex 驱动，业务方法需要留在 JVM 时，引入 `com.alibaba.agentrt:hands-sdk:0.1.0`。在 Agent 工具定义中配置 `route=hands` 和目标，用只允许该目标的执行凭据启动 Hands。

```java
var hands = new HandsWorker(endpoint, tokenSupplier, databasePath,
    workspaceId, manifest, Map.of("build", buildTool)).start();
```

`databasePath` 指向持久回执库。用 `job.executionId()` 作为业务幂等键。若结果丢失，用 `HandsWorker.Tool.recover` 查询原操作。结果仍不明时保留待查证状态。进程停止前关闭 Worker。

可以在源码根目录运行下面的示例测试。它使用已安装的原生 Codex、本地 Responses 模拟服务和 Java 工具，检查审批前没有执行业务操作。

```bash
mvn -T2 -f runtime/pom.xml -Pagentscope -pl :example-codex -am \
  -Dagentrt.test.cli="$PWD/clients/cli/dist/index.js" \
  -Dagentrt.test.codex="$(command -v codex)" test
```
