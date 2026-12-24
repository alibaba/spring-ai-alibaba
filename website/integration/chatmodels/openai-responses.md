# OpenAI Responses API

Spring AI 2.1 的 `OpenAiResponsesChatModel` 使用 OpenAI Responses API。使用该端点可调用 OpenAI 托管工具，传入图片和 PDF，并在多轮工具调用中回放加密推理。需要音频输入或输出时，使用 [Chat Completions](openai-chat.md#multimodal)。

## 配置与调用

使用 [版本与依赖](/docs/versions) 中的 Spring AI BOM 管理 `org.springframework.ai:spring-ai-starter-model-openai`。下例自动配置 Responses 聊天模型，并使用相同的 `ChatClient.Builder`。

```yaml
spring:
  ai:
    model:
      chat: openai
    openai:
      api-key: ${OPENAI_API_KEY}
      chat:
        api: responses
      responses:
        model: gpt-5-mini
        max-output-tokens: 1024
        reasoning-effort: medium
        reasoning-summary: auto
```

如果同一应用需要两个端点，手动构造所需的模型 Bean，给默认模型标记 `@Primary`，或为每个模型显式创建 `ChatClient`。Responses 的请求选项应使用 `OpenAiResponsesChatOptions`。连接属性可以继续使用 `spring.ai.openai.*`，Responses 专属设置放到 `spring.ai.openai.responses.*`。从 Chat Completions 迁移时，把输出上限改为 `max-output-tokens`。

```java
ChatResponse response = chatClientBuilder.build().prompt()
    .user("给出核对发票的三项检查要求")
    .options(OpenAiResponsesChatOptions.builder().maxOutputTokens(512))
    .call()
    .chatResponse();
```

需要流式文本时使用 `stream().content()`，需要完整消息和用量时读取 `stream().chatResponse()` 并保存聚合结果。

### 从 Chat Completions 切换

1. 确认端点提供 Responses API，记录模型和需要的工具。
2. 设置 `spring.ai.openai.chat.api=responses`，将请求级选项改为 `OpenAiResponsesChatOptions`，输出上限改为 `max-output-tokens`。
3. 先验证只包含文本的一次调用，再验证一个完整的工具循环和下一轮历史回放。服务托管工具需要在 Responses 设置中单独开启。

## 应用工具与托管工具 {#hosted-tools}

通过 `ChatClient.tools(...)` 注册 Java 函数，再由工具 Advisor 或 Agent 执行。网页搜索、文件查询和图像生成由 OpenAI 服务执行。以下示例启用网页搜索。

```properties
spring.ai.openai.responses.hosted-tools.web-search.enabled=true
spring.ai.openai.responses.hosted-tools.web-search.search-context-size=medium
```

原生结构化输出可通过 `.call().entity(MyType.class, spec -> spec.useProviderStructuredOutput())` 启用，Responses 适配器负责将 Schema 映射到对应请求字段。托管工具和输出格式均需由所选模型支持。[Responses API 工具和选项](https://docs.spring.io/spring-ai/reference/api/chat/openai-responses-chat.html)

## 继续对话与读取推理 {#statelessness}

Spring AI 2.1 适配器采用无状态调用，应用随下一次请求重新发送会话。请保留完整 `AssistantMessage` 和有序的 `getParts()`，包括函数调用 ID、推理项及同一端点返回的不透明负载。用 `getText()` 做界面展示。使用会话存储时，选择保留 Message Parts 的 [Session Memory](../chatclient.md#session-memory)。

模型返回的可读推理摘要可通过 `getReasoning()` 读取。回放时保留原始加密负载和消息顺序，尤其是在工具调用与工具结果之间。更换提供商时，依照目标适配器支持的消息类型处理历史。
