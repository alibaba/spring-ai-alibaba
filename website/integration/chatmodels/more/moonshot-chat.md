# Moonshot Kimi Chat

Kimi 可通过 Moonshot 开放平台、百炼中可用的 Kimi 部署或独立的 Spring AI Community 模块接入。模型 ID、推理字段和工具能力按所选服务确定。

## 直连 Moonshot

按 [OpenAI 兼容接入](../openai-compatible.md) 添加 `org.springframework.ai:spring-ai-starter-model-openai`。将 `MOONSHOT_BASE_URL` 设为 Moonshot 为账号提供的 Chat Completions 基地址，将 `MOONSHOT_CHAT_MODEL` 设为可用的模型 ID。

```yaml
spring:
  ai:
    model:
      chat: openai
    openai:
      api-key: ${MOONSHOT_API_KEY}
      base-url: ${MOONSHOT_BASE_URL}
      chat:
        model: ${MOONSHOT_CHAT_MODEL}
```

注入 `ChatClient.Builder` 后可沿用 `call().content()` 和 `stream().content()`。用推理模型执行多轮工具调用时，按 Moonshot 的要求回传完整消息和推理内容。[Moonshot 开放平台文档](https://platform.moonshot.cn/docs/)

## 其他接入

选择百炼部署时，根据目标 Kimi 模型的协议说明使用 [DashScope](../dashScope.md) 或 [百炼 OpenAI 兼容端点](../openai-compatible.md)。原 Moonshot 专用模块由 [Spring AI Community](https://github.com/spring-ai-community/moonshot) 维护，使用前请核对其 Spring AI 版本要求。
