---
title: "任务派发与 Worker 认领"
sidebar_label: "派发与认领"
description: "选择进程内调度、HTTP 长轮询或 RocketMQ，理解派发通知、租约和工具回执各自解决的问题。"
---

# 任务派发与 Worker 认领

一次任务可能先后由几个实例执行。Runtime 负责判断哪个实例有权推进当前 Turn。**通知告诉 Worker 有工作可做，认领成功才取得执行权。** 无论通知来自哪里，Worker 都按 `agentrt.v1` 读取已提交的状态，并带着本次认领的凭证提交结果。

## 选择通知方式

| 部署 | Worker 怎么发现工作 | 适用情况 |
| --- | --- | --- |
| [App Server](app-server.md) 内嵌 Worker | 提交后在进程内唤醒 | 在本地开发、调试和恢复任务 |
| [独立 Runtime](deployment.md) 与外部 Worker | Worker 向执行入口发起 HTTP 长轮询，有任务时服务提前返回 | 自有框架、独立网络或只允许出站连接的执行环境 |
| [Cloud Agents](../cloud/deployment.md) | Pi 和 Hands 直接订阅 RocketMQ，按通知中的标识认领或查证 | 多副本执行、定向控制和独立工具环境 |

Worker 运行在哪里和它如何获知新任务是两个选择。App Server 也可管理子进程，或由外部 Worker 接入。只要执行器与 Runtime 不在同一进程，就要配置可达的执行入口和对应凭据。

## Cloud Agents 如何派发

![Runtime 内置派发，Pi 和 Hands 直连 RocketMQ](/img/docs-3.0/dispatch-zh.svg)

Runtime 在保存任务的同一事务中写入待发记录。执行副本领取记录后在事务外发布，收到 Broker 确认后更新记录。发布期间发生故障可能产生重复通知。Runtime 按 `dispatchId` 核对目标，并在认领时检查版本、容量和执行资格。已失效的通知不能用来领取另一个 Turn。

| 路由 | 由谁处理 | 如何确认 |
| --- | --- | --- |
| `turn-ready` 普通 Topic | 有空闲槽位的 Pi 实例竞争领取 | 认领成功返回租约 |
| `turn-owner` LiteTopic | 当前 Pi 实例按实例 ID 接收控制 | 核验执行代次后确认收到，最终效果从会话事件读取 |
| `hands-commands`、`hands-controls` | Hands 按执行 ID 处理工具命令与取消 | 查证已有记录，启动前再次校验授权 |
| `hands-updates` | Runtime 接收工具进度和结果 | 校验执行 ID、尝试编号和回执 ID，唤醒原 Turn |

权限、配置和会话索引变更走独立的消息通道。应用通过会话接口和[事件订阅](subscriptions.md)观察结果，客户端无需连接 Broker。

## 如何判断卡在哪一步

- **已受理，仍在排队。** 检查兼容 Worker 的心跳、空闲容量、排空状态和派发积压。Broker 暂时不可用时，待发记录保留在执行库中。恢复后允许重发。
- **已认领，实例退出。** 租约失效后，兼容实例重新认领，按检查点继续。迟到的提交必须通过运行 ID、租约代次和状态版本校验。详见[接管规则](scheduling.md)。
- **工具已启动，回执未到。** Hands 可释放当前认领，完成后按原执行 ID 回传。Runtime 等待 30 秒仍未拿到完成回执时会安排查证。外部副作用不明时，按[核验规则](recovery.md)处理。
- **已发取消，状态还在运行。** `turn.control_received` 只说明执行实例收到了指令。继续观察最终状态，并确认外部工具是否已经停止。

部署时为不同环境配置独立的 Topic 前缀。监控派发积压、Worker 心跳和工具核验状态，参见[Cloud Agents 运维指南](../cloud/operations.md)。
