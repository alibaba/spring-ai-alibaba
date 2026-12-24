---
title: "自部署与运行维护"
description: "启动本机托管环境，连接独立 Runtime，检查授权、模型路由和控制面故障边界。"
---

# 自部署与运行维护

本机部署包含 Gateway、Control Plane、Agent Service、独立 Runtime、Agent Worker、Tool Worker、PostgreSQL、RocketMQ 和测试模型。仅向用户开放 Gateway。单人验证恢复机制可直接使用[本地快速开始](../quick-start.md)。

![外部入口与内部服务边界](/img/docs-3.0/cloud-zh.svg)

部署前核对三条路径。浏览器和 SDK 访问 Gateway。Agent Service 使用平台身份访问 Runtime。Pi 和 Hands 访问执行入口、Broker 和各自的资源。先验证会话提交与[任务认领](../runtime/dispatch.md)，再用第二个客户端验证[断线续读](../runtime/subscriptions.md)。

## 启动开发环境

在[源码根目录](../quick-start.md)操作。准备 JDK 21、Maven、Go 1.26、Node.js 22.19+、pnpm 11.22、Docker Compose v2 和已解压的 RocketMQ 5.5.1 二进制发行包。将 `AGENTSCOPE_JAVA_DIR` 指向[匹配的 AgentScope Java 源码](https://github.com/agentscope-ai/agentscope-java/tree/67e39b3dde535f0e6d908613b5d40ee7db8105d8)。本地 Maven 仓库已有匹配的 2.1.0-SNAPSHOT 时可略过 `sdk` 步骤。

```bash
make install
tools/managed-native.sh sdk "$AGENTSCOPE_JAVA_DIR"
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh ps
tools/managed-native.sh sdk-info
```

在 `http://127.0.0.1:18080` 用 `admin` 和 `cloud-agents/deploy/local/.env` 中的 `CONTROL_PLANE_BOOTSTRAP_PASSWORD` 登录，建立日常使用的账号并[创建会话](quick-start.md)。`init` 保留已有凭据。请保护 `.env` 和 `.env.runtime`，每个环境独立生成。`tools/managed-native.sh down` 停止平台并保留数据卷。

## 外接 Runtime

开发组合通过 `cloud-agents/deploy/runtime.yaml` 带起内核。外接时使用基础 `compose.yaml`，按照 [Runtime 部署](../runtime/deployment.md) 准备执行库和身份。

| 连接方 | 配置与核对项 |
| --- | --- |
| Agent Service | `MANAGED_AGENTS_RUNTIME_URL` 指向会话接口。`MANAGED_AGENTS_RUNTIME_KEY` 与 Runtime 的 `AGENTRT_PLATFORM_KEY` 匹配，至少 32 字节 |
| Agent Worker | `AGENTRT_URL` 指向执行接口。令牌允许的租户、Harness 和模型路由要与实际进程匹配。模型密钥只交给该 Worker |
| Tool Worker | `MANAGED_AGENTS_RUNTIME_URL` 指向执行接口。`MANAGED_AGENTS_RUNTIME_HANDS_TOKEN` 应允许平台配置的目标，默认 `managed-tools` |

## 控制面暂时不可用

Gateway 将会话请求直接转到 Agent Service。平台分别校验用户访问权和任务执行权，退出登录不会取消已受理的任务。授权和版本通过 RocketMQ 异步更新，撤权存在传播时间。

- 已有会话在访问授权有效时仍可读取和操作。已受理任务在执行许可有效、资源齐备时继续。
- 需要控制面核实的执行步骤可能挂起，恢复后再推进。新请求遇到未准备的配置或无法核实的授权可能返回 `503`，恢复后用原请求号重试。明确拒绝的权限需要重新授权。
- 会话索引短暂滞后时，按会话 ID 查询[实时快照](api.md)。任务一直排队时检查 Worker 路由和执行许可。

## 核对托管内核

新会话要求 Agent 定义、Runtime 与 Agent Worker 使用兼容的 Pi 1.10.0。扩容时复制同版本 Worker。若原定义使用其他内核，请先重新发布并新建会话，避免新进程打开不同内核的私有检查点。

发布前先做[托管执行验证](operations.md)。请区分进程健康和实际可用，检查请求已受理、Pi 已认领、模型调用完成以及工具结果已交回原 Turn 四个环节。
