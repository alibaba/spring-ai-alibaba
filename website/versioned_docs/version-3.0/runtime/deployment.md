---
title: "部署独立 Runtime"
description: "从单机 SQLite 迁移到共享执行架构，配置 PostgreSQL、Worker 与服务角色。"
---

# 部署独立 Runtime

当多个应用共用执行能力，或者需要在应用升级时继续处理原任务，可以独立部署 Runtime。先选状态存放位置，再决定推理和工具在哪运行。

| 形态 | 状态与计算 | 故障边界 |
| --- | --- | --- |
| 单机 App Server | 本地 SQLite，内嵌或子进程 Worker | 重启同一数据目录后恢复，机器关机会暂停本机执行 |
| 共享 Runtime | PostgreSQL，多副本服务与独立 Worker | 兼容实例认领未完成工作，数据库和工作区需要可用 |
| Cloud Agents | 平台在共享 Runtime 之上管理资源、授权与版本 | 还需考虑控制面依赖和授权有效期 |

![进程内、独立部署和托管平台](/img/docs-3.0/architecture-zh.svg)

先确定谁来提供 Worker，再规划副本数。自建服务需要自己部署与 Agent 匹配的 Worker。Cloud Agents 提供托管 Pi 和工具执行环境。同一套客户端可以切换服务地址，已有会话继续保存在原服务。

## 用 Compose 验证共享模式

在全新源码目录中准备 Docker Compose v2。生成器会独占创建 `.agentrt/config.json` 和 `.agentrt/local.env`，已有演示目录时请另外准备干净的工作目录。以下测试栈使用模拟模型、PostgreSQL 和独立的 Spring AI Worker，占用本机 8100 端口。

```bash
JOB_URL=http://fixture:9401/jobs node tools/runtime/config.mjs
docker compose --env-file .agentrt/local.env -f deploy/runtime/compose.yaml up -d --build --wait
curl -fsS http://127.0.0.1:8100/readyz
```

客户端仍选择 `local` 直连接口。单独的 Runtime 提供 API，浏览器页面由 App Server 或平台提供。停栈时执行下面的命令保留数据卷。

```bash
docker compose --env-file .agentrt/local.env -f deploy/runtime/compose.yaml down
```

## 拆分 Session 和 Execution

服务进程使用 `AGENTRT_MODE=all` 同时暴露两类接口。需要单独扩容时分别设置 `session` 和 `worker`，共享数据库写入地址、租户定义与授权配置。对外提供会话入口，执行入口只给受信 Worker。客户端进程的 `AGENTRT_MODE=local|cloud` 用来选连接，建议分开管理这些环境变量。

## 上线前核对

保持用户令牌、Worker 令牌和工具回执凭据隔离。确认备用 Worker 能读取原检查点、工作区和产物。用一次等待审批的任务验证实例替换，再用一次外部回执丢失验证去重。部署模板见 [Helm Chart](https://github.com/alibaba/spring-ai-alibaba/tree/feat/durable-runtime-standalone/deploy/runtime/helm)。
