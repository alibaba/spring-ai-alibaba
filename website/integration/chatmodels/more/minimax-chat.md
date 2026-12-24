# MiniMax Chat

Spring AI 2.1 通过 MiniMax 的 Anthropic 兼容端点接入聊天模型。使用 Spring AI BOM 和 `org.springframework.ai:spring-ai-starter-model-anthropic`：

```properties
spring.ai.model.chat=anthropic
spring.ai.anthropic.api-key=${MINIMAX_API_KEY}
spring.ai.anthropic.base-url=https://api.minimax.io/anthropic
spring.ai.anthropic.chat.model=MiniMax-M3
```

用 [Anthropic 适配器](anthropic-chat.md) 的调用方式发送同步、流式和工具请求。提示词缓存、多模态和结构化输出等能力按所选 MiniMax 模型与端点核对。[Spring AI MiniMax 接入](https://docs.spring.io/spring-ai/reference/api/chat/minimax-chat.html) · [MiniMax Anthropic 兼容 API](https://platform.minimax.io/docs/api-reference/text-anthropic-api)
