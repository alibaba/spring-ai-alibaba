---
title: "验证托管执行与升级"
description: "检查 Pi 配置，验证模型与工具回填，排空旧版本并安全回退。"
---

# 验证托管执行与升级

服务启动后，先确认 Worker 有权认领平台任务，再用一次真实的工具调用检查从模型决策到结果回填的完整路径。以下命令在[自部署指南](deployment.md)使用的仓库根目录执行。

## 检查配置与执行链路

```bash
tools/managed-native.sh check-pi-config
```

本地 Compose 检查会核对平台租户、Pi 版本、副本、模型路由和 Hands 目标，输出汇总。请勿把包含凭据的完整 Compose 配置贴到日志中。任务长时间排队时，先比对 Agent 定义、Worker 的授权范围和实际启动配置。

| 要验证什么 | 操作 | 通过标准 |
| --- | --- | --- |
| 受理和恢复 | 构建开发镜像后运行 `tools/managed-native.sh test-pi` | 隔离环境中两个 Pi 副本可以交接，审批后工具结果回到原任务 |
| 已部署模型和工具 | 使用专门的只读 Agent 运行下方探针 | 模型发起调用，工具返回内容，模型再次推理并输出预期标记 |
| 实际客户端访问 | 用普通用户通过 Gateway 提交并从另一端查回回执 | 两端看到相同的 Turn ID，未获授权的用户不能读取结果 |

探针 Agent 只开放 `read_resource`。在工作区发布名为 `review` 的 Skill，最后一行写入唯一的非敏感标记。为当前终端配置 Gateway 地址 `AGENTRT_URL`、用户令牌 `AGENTRT_TOKEN`、Agent ID `AGENTRT_PROBE_AGENT` 和标记 `AGENTRT_PROBE_MARKER`。使用其他空间时还要设置 `AGENTRT_TENANT` 和 `AGENTRT_NAMESPACE`。

```bash
tools/managed-native.sh check-pi
```

该探针会产生模型费用，成功后归档探测会话。适合发布验收，容器存活检查可使用普通健康端点。

## 暂停接单并处理存量任务

升级前备份执行库和工作区，记录旧镜像、配置、状态格式和未完成任务。以下操作会暂停当前环境的新请求。先在隔离环境演练。

```bash
MANAGED_AGENTS_RUNTIME_ADMISSION=drain tools/managed-native.sh up -d --wait --no-deps agent-service
tools/managed-native.sh drain-status --local
```

待所有 Agent Service 副本加载配置后，新建会话和新 Turn 应返回 HTTP 503。已有请求仍可查询、审批或用原请求号找回。**保留旧 Worker**，直到旧版本不再需要它认领任务。

- 按租户和定义版本检查 `active_turns`、`approvals`、`in_flight_tools`、`unknown_results`。受影响版本的四项都应为零。对结果不明的写入先[核验外部操作](../runtime/recovery.md)。
- 再检查 Agent Service 已受理、尚未交给 Runtime 的请求。历史会话数可以大于零。回退时也检查当前版本。
- 外接 PostgreSQL 时，配置指向执行库的只读连接，运行 `tools/managed-native.sh drain-status`。用 Helm 部署时，通过 `managedAdmission` 控制接单，`piWorker.replicas` 控制同版本副本数。

## 恢复接单与回滚

先更新 Runtime，再更新 Agent Service 和匹配的执行器。确认新版本能够读取已有状态后，再恢复接单。

```bash
MANAGED_AGENTS_RUNTIME_ADMISSION=active tools/managed-native.sh up -d --wait --no-deps agent-service
```

如果验证失败，保持暂停状态，恢复兼容的镜像和配置，重新核验存量。新版本已写入旧版无法读取的检查点时，保留兼容执行器完成这些任务。不要通过改写 Harness 标识让新 Worker 强行接管。
