# Chat Models 对比

先选择模型所在的服务与协议，然后按 [版本与依赖](/docs/versions) 导入 BOM，添加接入指南列出的 starter，并设置 `spring.ai.model.chat`。应用可继续通过 `ChatClient` 或 `ReactAgent` 使用配置好的 `ChatModel`。

- **百炼模型**走 [原生 DashScope](dashScope.md) 或 [百炼 OpenAI 兼容端点](openai-compatible.md)，由具体模型的 API 支持范围决定。
- **托管模型**可直连 [OpenAI](openai-chat.md)、[Anthropic](more/anthropic-chat.md) 或 [Google GenAI](more/google-genai-chat.md)，也可使用已部署在 [Azure / Microsoft Foundry](more/azure-openai-chat.md) 或 [Amazon Bedrock](more/bedrock-converse.md) 的模型。
- **本地模型**可通过 [Ollama](ollama-chat.md)、[Docker Model Runner](more/dmr-chat.md) 或其他 [OpenAI 兼容服务](openai-compatible.md) 接入。

下表以 Spring AI 2.1 系列为基准。每行表示适配器可以处理的能力，实际情况取决于所用模型、API 端点和账号权限。使用 Agent 原生结构化输出时，同时核对模型是否接受 JSON Schema。[Spring AI 原生结构化输出参考](https://docs.spring.io/spring-ai/reference/api/structured-output/native.html)

| 接入 | 主要输入 | 工具调用 | 流式响应 | 备注 |
| --- | --- | --- | --- | --- |
| [Anthropic Claude](more/anthropic-chat.md) | 文本、PDF、图像 | 支持 | 支持 | Anthropic API |
| [DashScope](dashScope.md) | 文本、图像、音频、视频 | 支持 | 支持 | 百炼原生端点，Extensions 提供 HTTP 和 SDK |
| [DeepSeek](deepseek-chat.md) | 文本 | 支持 | 支持 | 原生适配器；也可走 [OpenAI 兼容端点](openai-compatible.md) |
| [Google GenAI](more/google-genai-chat.md) | 文本、PDF、图像、音频、视频 | 支持 | 支持 | Gemini Developer API 或 Vertex AI |
| [Groq](more/groq-chat.md) | 文本、图像 | 支持 | 支持 | OpenAI 兼容端点 |
| [Mistral AI](more/mistralai-chat.md) | 文本、图像、音频 | 支持 | 支持 | 模型能力随端点而异 |
| [MiniMax](more/minimax-chat.md) | 文本、图像 | 支持 | 支持 | Anthropic 兼容端点 |
| [Moonshot Kimi](more/moonshot-chat.md) | 按所选模型 | 支持 | 支持 | Moonshot OpenAI 兼容端点或百炼 |
| [NVIDIA](more/nvidia-chat.md) | 文本、图像 | 支持 | 支持 | OpenAI 兼容端点 |
| [Ollama](ollama-chat.md) | 文本、图像 | 支持 | 支持 | 可本地部署 |
| [OpenAI Chat Completions](openai-chat.md) | 文本、图像、音频 | 支持 | 支持 | 支持文本和音频输出，可接部分兼容端点 |
| [OpenAI Responses](openai-responses.md) | 文本、图像、PDF | 支持 | 支持 | 支持文本和图像输出、服务端工具 |
| [Perplexity](more/perplexity-chat.md) | 文本 | — | 支持 | OpenAI 兼容端点 |
| [Qxotic jinfer](https://docs.spring.io/spring-ai/reference/api/chat/jinfer-chat.html) | 文本、图像、音频、视频，取决于本地模型 | 支持 | 支持 | JVM 内推理 |
| [Amazon Bedrock Converse](more/bedrock-converse.md) | 文本、图像、视频、文档 | 支持 | 支持 | 支持的媒体格式随模型而异 |

完整的重试、可观测性、原生 JSON、本地部署以及协议兼容性见 [Spring AI Chat Models 对照表](https://docs.spring.io/spring-ai/reference/api/chat/comparison.html)。

## 阿里云百炼

[DashScope](dashScope.md) 由 Spring AI Alibaba Extensions 提供。可通过百炼原生 DashScope API 或 OpenAI 兼容 API 调用 Qwen、GLM、Kimi 等模型，具体入口依据模型文档确定。需要图像或音视频的场景，参见 [DashScope 多模态](../multimodals/dashscope-multimodal.md)。需要分类、明确选项或等级评分的场景，参见 [Decision Models](../decision-models/overview.md)。

## 选择协议和调用层

使用 OpenAI 托管网页搜索或文件查询时，选 [Responses](openai-responses.md)。接入兼容服务器或需要音频输入输出时，核对 [Chat Completions](openai-chat.md) 的支持范围。百炼的原生 HTTP、SDK 与兼容协议的缓存设置不同，升级时先确认所用适配器。 [DashScope 提示词缓存](dashScope.md#prompt-caching)

只发送一次请求、接收模型输出时，通过 [ChatClient](../chatclient.md) 调用。需要跨工具、会话和检查点的任务编排时，将所选 `ChatModel` 交给 [ReactAgent](/docs/frameworks/agent-framework/tutorials/agents)。

## 旧版集成迁移

| 旧接入 | 2.1.x 入口 |
| --- | --- |
| Vertex AI Gemini Chat | [Google GenAI 的 Vertex AI 模式](more/google-vertexai.md) |
| 独立 Azure OpenAI、OpenAI SDK | [Azure / Microsoft Foundry](more/azure-openai-chat.md) 与 [统一 OpenAI 模块](more/openai-sdk-chat.md) |
| 独立 MiniMax | [Anthropic 兼容模式](more/minimax-chat.md) |
| Hugging Face、OCI GenAI、千帆、智谱 | 各自的 [Hugging Face](more/huggingface.md)、[OCI](more/oci-genai/cohere-chat.md)、[千帆](../multimodals/image/qianfan-image.md)、[智谱](more/zhipuai-chat.md) 迁移说明 |
