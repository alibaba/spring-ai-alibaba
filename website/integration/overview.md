---
title: 生态集成
sidebar_label: 生态集成起步
slug: /
description: 在 Spring AI Alibaba 2.1.x 中接入模型、知识库、向量库、工具和 MCP。
---

# 生态集成

Spring AI Alibaba 负责 Agent 与 Graph 编排。按业务所需，为应用接入聊天模型、媒体服务、知识源和工具。阿里云百炼、Nacos 及部分向量库存储由 Spring AI Alibaba Extensions 提供，其他通用适配器由 Spring AI 提供。

## 1. 对齐依赖

新建项目使用 Spring Boot `4.2.0`、Spring AI `2.1.0` 和 Spring AI Alibaba `2.1.0.1`。接入百炼、Nacos MCP 或 Extensions 中的文档处理和向量库时，再导入 Extensions `2.1.0.1` BOM。Spring AI 的 starter 通常使用 `org.springframework.ai`，Extensions 的 starter 使用 `com.alibaba.cloud.ai`。具体 BOM 和适用版本见 [版本与依赖](/docs/versions)。

## 2. 按任务选择集成

| 我需要完成的任务 | 从这里开始 |
| --- | --- |
| 调用百炼、OpenAI、Claude、Gemini 或本地模型 | [模型选型](chatmodels/comparison.md) → 选择 starter 和模型 → 用 [ChatClient](chatclient.md) 发出首个请求 |
| 接入已有知识库或自建 RAG | [RAG 接入路径](rag/retrieval-augmented-generation.md) · [百炼知识库与可运行示例](rag/bailian-knowledge.md#run-bailian-rag) |
| 导入文件或复用已经算好的向量 | [文档读取与切分](rag/etl-pipeline.md) · [预计算向量](rag/vectordbs/precomputed-embeddings.md) |
| 让模型调用应用方法，或接入远程工具 | [工具调用](toolcalls/tool-calls.md) · [MCP](mcps/mcp-overview.md) · [Nacos 注册与发现](mcps/nacos/nacos-mcp.md) |
| 做分类、选择、质量评分 | [Decision Models](decision-models/overview.md) · [RAG 文档筛选与重排](rag/decision-post-processors.md) |
| 读图、生成图片或处理音视频 | [多模态接入](multimodals/multimodality.md) · [百炼多模态](multimodals/dashscope-multimodal.md) · [Google GenAI](multimodals/google-genai.md) |

第一次开发 Agent 时，可以先运行 [ReactAgent 快速开始](/docs/quick-start)。

## 3. 从旧版本升级时验证

| 升级前你在用 | 要修改或验证 |
| --- | --- |
| 聊天历史、流式 UI 或模型切换 | 2.1.0.0 开始，推理、媒体与工具调用通过有序 Message Parts 传递。界面可读文本，保存和回放时保留完整消息。使用旧 `ChatMemory` 的 ChatClient 应规划 [Session Memory 迁移](chatclient.md#session-memory)。 |
| ChatClient 执行工具或 Agent 等待工具审批 | 检查请求绑定的回调和审批恢复。2.1.0.1 的 ReactAgent 可以分别配置工具发现与执行权限。 [工具调用](toolcalls/tool-calls.md) · [按需发现](toolcalls/tool-search.md) |
| OpenAI Chat Completions | 2.1.0.0 起可按需切换至 [Responses](chatmodels/openai-responses.md)。验证所用模型的托管工具、消息回放和输出格式。 |
| 百炼原生模型或兼容端点 | 2.1.0.0 更新了原生路由、媒体和知识接口。2.1.0.1 可使用原生 HTTP Schema 输出、连接池和提示词缓存。升级后检查同步响应、流取消和用量。 [DashScope](chatmodels/dashScope.md) · [Qwen4 兼容端点缓存](chatmodels/openai-compatible.md#dashscope-qwen4-cache) |
| MCP 客户端或 Nacos 网关 | 核对每个后端的协议。先保留存量连接，再为已升级的端点配置 Modern，并逐个验证工具列表和调用。 [Modern MCP](mcps/mcp-modern-server-boot-starter-docs.md) |
| 向量索引或自定义 RAG | 检查索引维度、文档标识和过滤条件。已有知识源可以在 2.1.0.1 用同一个 `DocumentRetriever` 接入 Graph 和 Agent。 [RAG 组件](rag/retrieval-augmented-generation.md) |

[2.1.0.0 发布说明](https://github.com/alibaba/spring-ai-alibaba/releases/tag/v2.1.0.0) · [2.1.0.1 发布说明](https://github.com/alibaba/spring-ai-alibaba/releases/tag/v2.1.0.1) · [Extensions 2.1.0.1 发布说明](https://github.com/spring-ai-alibaba/spring-ai-extensions/releases/tag/v2.1.0.1)
