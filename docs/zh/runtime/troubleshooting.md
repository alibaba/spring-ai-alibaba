---
title: "诊断未完成的任务"
description: "按任务状态区分连接问题、Worker 不匹配、审批等待和外部结果不明。"
---

# 诊断未完成的任务

先保留 `sessionId`、`requestId`、`turnId` 和最后一个已提交事件的游标。不要为排障直接创建第二个任务。以下命令假设已按[快速开始](../quick-start.md)配置 `agentrt`。

```bash
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" receipt "$REQUEST_ID"
agentrt --session "$SESSION_ID" turn "$TURN_ID"
```

| 现象 | 先检查 | 下一步 |
| --- | --- | --- |
| 提交后终端断开 | 原请求是否有回执 | 查到任务就续读。重试时保持原请求号和载荷 |
| 长时间排队 | 前序任务、Worker 容量、Harness 和状态版本 | 排除前序阻塞，启动与定义匹配的 Worker |
| 任务在等待 | 审批、设备、定时器或工具回执 | 找到原互动或原执行号，避免新建调用 |
| 设备重新连接后仍未继续 | 绑定的设备、目录、回执与当前权限 | 接回原目录，核实未确认的写入 |
| 事件断档或游标失效 | 游标所属会话和读取权限 | 清空预览，读取最新快照，从快照游标继续 |
| 重启后找不到会话 | 服务地址、租户、身份、数据目录 | 核对 `AGENTRT_HOME`、`AGENTRT_APP_HOME` 或数据库连接 |

## 什么时候需要人工介入

`program_changed` 表示当前程序与已有执行记录不匹配。`program_history_invalid` 表示历史缺失或校验失败。前者需要兼容的程序，后者需要核实并修复持久记录。若外部系统无法确认副作用，先与业务负责人核对，再决定如何处理原操作。

排查托管会话时还要检查[控制面的依赖](../cloud/deployment.md)。提交诊断信息时省略令牌、私有消息和工具敏感参数。
