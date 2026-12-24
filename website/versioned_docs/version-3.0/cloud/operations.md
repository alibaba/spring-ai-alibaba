---
title: "验证托管执行与升级"
description: "检查 Pi 配置，验证模型与工具回填，排空旧版本并安全回退。"
---

# 验证托管执行与升级

服务启动后，先确认 Worker 有权认领平台任务，再用一次真实的工具调用检查从模型决策到结果回填的完整路径。以下命令在[自部署指南](deployment.md)使用的仓库根目录执行。

[执行派发与定向控制](../runtime/dispatch.md) · [多副本订阅与慢连接](../runtime/subscriptions.md)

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

## 运行观测与单实例排空

在独立 Runtime 的内网地址打开 `/ops`。Compose 网络中的默认地址为 `http://runtime:8100/ops`，默认不向宿主机发布端口。分开部署会话与执行服务时，请访问执行服务。使用当前租户的管理员令牌登录，先看在线实例、空闲槽位、到期派发积压和模型重试。输入 Session ID 和 Turn ID，可以沿事件时间线检查等待、接管、工具回执和最终状态。界面每 10 秒刷新实例和积压，任务时间线按需查询。

自部署时可在 `runtime.yaml` 对应的环境中设置独立的 `AGENTRT_ADMIN_TOKEN`，至少 32 个字符，所有 Runtime 副本保持一致。默认未设置。管理员能操作任务和实例，请使用密钥管理服务，通过受控内网和 TLS 访问，勿将令牌分发给终端用户。Gateway 不转发这些接口。

| 管理接口 | 用途 |
| --- | --- |
| `GET /metrics` | 默认返回 JSON。使用 `Accept: text/plain` 抓取 Prometheus 指标。`gauges` 来自共享数据库，跨副本查询取一份。`counters` 随单个进程重启清零，按各副本速率求和。 |
| `POST /v1/admin/workers` | 查看实例 ID、身份、版本、容量、占用、心跳和排空状态。 |
| `POST /v1/admin/drain` | 传入 `subject`、`instanceId` 和 `enabled: true` 停止单实例认领新任务。已有租约可继续提交。等待 `busy` 归零并检查尚在运行的外部工具，再替换实例。传入 `false` 恢复认领。 |
| `POST /v1/admin/diagnostics` | 传入 `sessionId` 和 `turnId`。每页最多 100 个事件，将 `next` 作为下一页的 `after`。查看 Trace ID、等待原因、执行标识、认领实例、模型尝试和用量，不返回消息正文、模型输入或工具参数。 |

请求使用 `Authorization: Bearer <token>`。POST 使用 `Content-Type: application/json`，请求体为 `{"version":"agentrt.v1","data":{}}`，参数放在 `data` 中。排空单个 Worker 时，其余兼容实例仍可接单。需要整个服务暂停接单时使用下一节的部署开关。

配置 `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` 为内部 OTLP HTTP 接收地址（含 `/v1/traces`）后，Runtime 按已提交的执行事件和派发记录异步导出业务 Span。Gateway 在提交请求时传递或生成 `traceparent`。同一 Turn 换实例后沿用原 Trace ID。未采样的请求不导出。导出失败不阻塞执行，可通过 `agentrt_trace_dropped_total` 检查丢弃量。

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

### 排查会话订阅延迟

在同时提供会话和执行接口的 Runtime 副本上查看 `/metrics`。在同一时间段内，比较 `session_readers_total` 与 `session_page_reads_total` 的增量，可以估算每次读取事件页服务了多少次逻辑读取。每次读页还需要权限和状态查询。该比值不代表数据库 SQL 次数。

如果 `session_slow_disconnects_total` 持续增加，先检查客户端事件处理速度和代理缓冲。订阅端应按最后处理的事件游标续读。`session_preview_dropped_total` 增长表示部分实时预览被跳过，已提交事件可以单独补读。各副本使用同一份至少 32 个字符的 `AGENTRT_PREVIEW_KEY` 后，可跨副本传递加密的实时预览。
