---
sidebar_position: 3
---

# Vertex AI Gemini Chat

原有 Vertex AI Gemini Chat 迁移到 [Google GenAI Chat](more/google-genai-chat.md)。在 Spring AI BOM 下使用 `org.springframework.ai:spring-ai-starter-model-google-genai`。使用 Vertex AI 时，在部署环境配置 Google Cloud 应用默认凭据（ADC），再设置项目和区域：

```properties
spring.ai.model.chat=google-genai
spring.ai.google.genai.project-id=${GOOGLE_CLOUD_PROJECT}
spring.ai.google.genai.location=global
spring.ai.google.genai.chat.model=gemini-2.5-flash
```

在项目中启用 Vertex AI API，并选择模型可用的区域。如果使用 API Key 直连 Gemini Developer API，参见 [Google GenAI 的 Developer API 模式](more/google-genai-chat.md#option-1-gemini-developer-api-api-key)。使用 Vertex AI 时，工具回放与缓存选项见 [Gemini 推理](more/google-genai-chat.md#thinking) 和 [上下文缓存](more/google-genai-chat.md#context-caching)。

## Multimodal

聊天可接收图像、PDF、音频或视频，具体格式随模型而异。参见 [Google GenAI Chat 多模态示例](more/google-genai-chat.md#multimodal)。独立的图像生成、语音合成和转录见 [Google GenAI 多模态服务](../multimodals/google-genai.md)。
