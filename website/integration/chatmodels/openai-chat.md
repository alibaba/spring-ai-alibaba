---
sidebar_position: 4
description: 使用 Spring AI 2.1 接入 OpenAI Chat Completions，配置模型、流式调用、工具、媒体和原生结构化输出。
---

# OpenAI Chat Completions

Spring AI 2.1 的 `spring-ai-openai` 模块使用 OpenAI Java SDK。`OpenAiChatModel` 调用 Chat Completions，也能连接实现该协议的服务。需要 OpenAI 托管工具、PDF 输入或加密推理回放时，使用同一 starter 的 [Responses API](openai-responses.md)。

## 安装与配置

通过 [Spring AI BOM](/docs/versions) 管理版本，并添加 starter。

```xml
<dependency>
  <groupId>org.springframework.ai</groupId>
  <artifactId>spring-ai-starter-model-openai</artifactId>
</dependency>
```

将 OpenAI API Key 传入环境变量 `OPENAI_API_KEY`。下例显式选择 Chat Completions。若应用只需要聊天能力，可将 `spring.ai.model.embedding` 设为 `none`。

```yaml
spring:
  ai:
    model:
      chat: openai
    openai:
      api-key: ${OPENAI_API_KEY}
      chat:
        api: chat-completions
        model: gpt-5-mini
        max-completion-tokens: 1024
```

| 属性 | 用途 |
| --- | --- |
| `spring.ai.openai.base-url`、`api-key` | 通用连接。聊天专属的 `spring.ai.openai.chat.base-url`、`api-key` 优先 |
| `spring.ai.openai.organization-id`、`project-id` | 在有多个组织或项目时明确请求归属 |
| `spring.ai.openai.timeout`、`max-retries` | SDK 超时和重试设置。设置应用侧重试时一起核对两层次数和超时 |
| `spring.ai.openai.chat.model` | 目标模型或兼容服务中的模型 ID |
| `spring.ai.openai.chat.max-completion-tokens` | 生成上限，包含推理 Token。对于接受旧参数的端点，也可使用 `max-tokens`，两者只设置一项 |
| `spring.ai.openai.chat.reasoning-effort` | 对支持该选项的模型控制推理力度 |
| `spring.ai.openai.chat.temperature`、`top-p` | 采样选项。对不接受采样参数的推理模型省略这些设置 |

## 调用与运行时选项 {#chat-options}

从 Spring Boot 注入 `ChatClient.Builder` 或 `ChatModel`。`ChatClient` 接收选项 Builder，直接调用 `ChatModel` 时将已构建的选项放进 `Prompt`。

```java
var chatClient = chatClientBuilder.build();

ChatResponse response = chatClient.prompt()
    .system("回答应简洁，并按步骤列出")
    .user("如何核对发票？")
    .options(OpenAiChatOptions.builder().maxCompletionTokens(512))
    .call()
    .chatResponse();

Flux<String> text = chatClient.prompt()
    .user("给出一份发票核对清单")
    .stream()
    .content();
```

需要工具、结束状态或 Token 用量时，读取 `chatResponse()`。流式调用可通过 `stream().chatResponse()` 保留文本之外的事件。需要显式请求流尾用量时，设置 `spring.ai.openai.chat.stream-usage=true`。用 `ChatClient.tools(...)` 注册应用内工具，由工具 Advisor 管理多轮执行。若直接调用 `ChatModel`，由调用方执行工具并回传对应结果。[ChatClient](../chatclient.md) · [工具调用](../toolcalls/tool-calls.md)

## 结构化输出 {#structured-outputs}

对支持 JSON Schema 的模型，使用 `useProviderStructuredOutput()` 将 Schema 交给服务端。需要额外校验时可以同时调用 `validateSchema()`。

```java
record InvoiceCheck(String item, boolean required) {}

InvoiceCheck check = chatClient.prompt()
    .user("给出第一项必做的发票核对要求")
    .call()
    .entity(InvoiceCheck.class, spec -> spec.useProviderStructuredOutput().validateSchema());
```

自定义 Schema 可以通过 `OpenAiChatOptions.Builder.outputSchema(schema)` 传入。若兼容服务只支持 JSON 对象模式，由应用校验字段和类型。完整用法见 [Spring AI 原生结构化输出](https://docs.spring.io/spring-ai/reference/api/structured-output/native.html)。

## 多模态输入与音频输出 {#multimodal}

在支持图片的模型上，可用 `Media` 附加本地资源或可访问的图片 URL。图片输入与图片生成是不同能力。

```java
String description = chatClient.prompt()
    .user(user -> user.text("描述这张图表")
        .media(MimeTypeUtils.IMAGE_PNG, new ClassPathResource("chart.png")))
    .options(OpenAiChatOptions.builder().model("gpt-4o-mini"))
    .call()
    .content();
```

支持音频的型号可接收 MP3 或 WAV。需要同步音频输出时，选择支持该能力的模型，配置 `outputModalities` 为 `text` 和 `audio`，再用 `outputAudio` 选择音色和格式。生成的音频从 `AssistantMessage.getMedia()` 读取。仅需朗读或转写时，可选用独立的 [语音合成](../multimodals/audio/speech/openai-speech.md) 和 [音频转写](../multimodals/audio/transcriptions/openai-transcriptions.md) 模型。[OpenAI 音频指南](https://platform.openai.com/docs/guides/audio)

## 提示词缓存与推理回放 {#prompt-caching}

对支持 Prompt Caching 的 OpenAI 模型，尽量让系统消息、工具定义和参考资料构成稳定前缀。`spring.ai.openai.chat.prompt-cache-key` 或 `OpenAiChatOptions.Builder.promptCacheKey(...)` 可为相关请求提供稳定的路由键。是否命中和最短前缀长度由服务决定。通过响应的 `Usage.getCacheReadInputTokens()` 检查缓存读取量。[OpenAI Prompt Caching](https://platform.openai.com/docs/guides/prompt-caching)

部分 OpenAI 兼容服务会返回 `reasoning_content`。读取 `AssistantMessage.getReasoning()` 供展示，并在后续调用中保留完整 `AssistantMessage` 和有序 Message Parts。若服务拒绝回传该字段，对该连接设置 `spring.ai.openai.chat.replay-reasoning-content=false`。[OpenAI 兼容接入](openai-compatible.md)

## 底层 SDK 与手动配置 {#low-level-api}

不使用 Spring Boot 时可引入 `org.springframework.ai:spring-ai-openai`，并构建 `OpenAiChatModel`。

```java
var options = OpenAiChatOptions.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .model("gpt-5-mini")
    .build();
var model = OpenAiChatModel.builder().options(options).build();
String answer = model.call("总结发票核对的基本步骤");
```

需要自定义 HTTP 客户端时，可向模型构建器注入 OpenAI SDK 客户端。

### 文件管理 {#low-level-file-api}

文件上传和管理使用 SDK 的文件接口。上传后的文件 ID 可在支持文件输入的请求中引用。[OpenAI Java SDK](https://github.com/openai/openai-java)

## OpenAI 兼容服务的扩展字段 {#openai-compatible-servers}

`spring.ai.openai.chat.extra-body` 和 `OpenAiChatOptions.Builder.extraBody(Map)` 可把额外字段写入 Chat Completions 请求顶层。只传服务明确支持的字段。百炼、DeepSeek、vLLM 和本地服务的连接方式见 [OpenAI 兼容接入](openai-compatible.md)，Azure 的部署名与身份认证见 [Azure / Microsoft Foundry](more/azure-openai-chat.md)。

## Responses API

在同一 starter 下设置 `spring.ai.openai.chat.api=responses` 选择 `OpenAiResponsesChatModel`，请求配置使用 `spring.ai.openai.responses.*`。[Responses API 接入](openai-responses.md) · [Spring AI OpenAI Chat 参考](https://docs.spring.io/spring-ai/reference/api/chat/openai-chat.html)
