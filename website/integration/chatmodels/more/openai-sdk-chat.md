# OpenAI SDK Chat 迁移

Spring AI 2.1 的 `spring-ai-openai` 使用官方 OpenAI Java SDK，并统一了原有的 OpenAI、OpenAI SDK 和 Azure OpenAI 集成。应用迁移时，可以沿用已有的 ChatClient 和 Agent 调用代码。

| 旧入口 | 2.1 对应入口 |
| --- | --- |
| `org.springframework.ai:spring-ai-starter-model-openai-sdk` | `org.springframework.ai:spring-ai-starter-model-openai` |
| `OpenAiSdkChatModel` 和 `OpenAiSdkChatOptions` | `OpenAiChatModel` 和 `OpenAiChatOptions` |
| `spring.ai.openai-sdk.*` | `spring.ai.openai.*`，模型和请求选项位于 `spring.ai.openai.chat` 下 |
| 自定义 SDK 客户端 | 将 `OpenAIClient` 和 `OpenAIClientAsync` 传给 `OpenAiChatModel.Builder` |

迁移后按 [Chat Completions](../openai-chat.md) 验证同步和流式请求。若原来通过 SDK 接入 Azure，按 [Azure OpenAI / Microsoft Foundry](azure-openai-chat.md) 核对端点、部署及凭证。使用其他供应商端点时，按 [OpenAI 兼容接入](../openai-compatible.md) 核对模型和能力。

[Spring AI 升级说明](https://docs.spring.io/spring-ai/reference/upgrade-notes.html)
