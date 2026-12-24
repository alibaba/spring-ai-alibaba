---
sidebar_position: 1
description: 使用 Spring AI Alibaba 接入百炼原生 DashScope HTTP 和 Java SDK，配置模型、连接、结构化输出与提示词缓存。
---

# DashScope

DashScope 是 Spring AI Alibaba Extensions 提供的百炼原生模型适配器。接入 Qwen、GLM、Kimi 等百炼模型时，先核对该模型支持的地域、业务空间、协议和输入模态。[百炼模型列表](https://docs.bailian.console.aliyun.com/zh/model-studio/models)

## 安装与配置

按 [版本与依赖](/docs/versions) 导入 Extensions BOM。提示词缓存、原生 JSON Schema 和托管 HTTP 连接使用 Extensions `2.1.0.1` 或同版本线具备这些能力的更新版本。

| 接入方式 | Starter（组 ID 为 `com.alibaba.cloud.ai`） | 聊天选择器 `spring.ai.model.chat` | 聊天属性前缀 |
| --- | --- | --- | --- |
| 原生 HTTP | `spring-ai-alibaba-starter-dashscope` | `dashscope` | `spring.ai.dashscope.chat` |
| 原生 Java SDK | `spring-ai-alibaba-starter-dashscope-sdk` | `dashscope-sdk` | `spring.ai.dashscope.sdk.chat` |

以原生 HTTP 为例，在 `pom.xml` 添加依赖。

```xml
<dependency>
  <groupId>com.alibaba.cloud.ai</groupId>
  <artifactId>spring-ai-alibaba-starter-dashscope</artifactId>
</dependency>
```

在对应业务空间创建 API Key，通过环境变量 `DASHSCOPE_API_KEY` 注入。以下配置在 Spring Boot 中创建 `DashScopeChatModel`，也可注入 `ChatClient.Builder`。

```yaml
spring:
  ai:
    model:
      chat: dashscope
    dashscope:
      api-key: ${DASHSCOPE_API_KEY}
      chat:
        model: qwen-plus
        max-completion-tokens: 1024
```

使用 SDK 时，将 starter 换为上表中的 SDK 依赖，并应用以下配置。使用自定义业务空间地址时，SDK 的 `base-url` 应包含 `/api/v1`。HTTP starter 的 `base-url` 是主机地址，原生请求路径由适配器拼接。连接配置和 Key 必须匹配模型所在地域。HTTP 的 `spring.ai.dashscope.chat.base-url`、`api-key` 和 `workspace-id` 可覆盖相应的通用连接项。[百炼 API Key](https://help.aliyun.com/zh/model-studio/get-api-key)

```yaml
spring:
  ai:
    model:
      chat: dashscope-sdk
    dashscope:
      sdk:
        api-key: ${DASHSCOPE_API_KEY}
        chat:
          model: qwen-plus
          max-tokens: 1024
```

## 同步、流式与请求选项 {#chat-options}

```java
var chatClient = chatClientBuilder.build();

String answer = chatClient.prompt().user("列出三项发票核对要点").call().content();

Flux<String> stream = chatClient.prompt()
    .user("解释发票号码与订单号的区别")
    .stream()
    .content();

ChatResponse response = chatClient.prompt()
    .user("用一句话总结审批规则")
    .options(DashScopeChatOptions.builder().maxCompletionTokens(128))
    .call()
    .chatResponse();
```

原生 HTTP 用 `DashScopeChatOptions`，SDK 用 `DashScopeSdkChatOptions`。`ChatClient.options(...)` 接收 Builder，并将显式值与默认选项合并。直接调用 `ChatModel.call(Prompt)` 时，提供商选项需先构建。要保留模型默认值，可从 `chatModel.getOptions().mutate()` 创建变体。升级旧配置时，将 `chat.options.model` 等属性迁到相应的 `chat` 层。使用原生 Tools 时，可通过 `enable-search` 启用模型支持的联网搜索。应用函数通过 `ChatClient.tools(...)` 或 `toolCallbacks(...)` 注册，由工具 Advisor 或 Agent 执行。[ChatClient](../chatclient.md) · [DashScope 工具执行](../toolcalls/tool-calls.md#dashscope-工具执行)

### 多轮工具调用的 Token 用量

HTTP 和 SDK 都会汇总同一请求内多轮模型调用的用量。同步调用读取 `getMetadata().getUsage()`，流式调用读取最后一个带有效用量的事件，即使该事件没有正文。使用 HTTP 时，可通过 `Usage.getNativeUsage()` 查看服务返回的原始 Token 明细。

## 百炼模型路由与多轮推理

HTTP 与 SDK 会根据已知型号选择原生端点。例如 `qwen4-max` 和 `qwen3.8-flash` 的纯文本请求也走多模态端点，`glm-5.3` 走文本端点。部署别名需要固定选路时配置 `multi-model`。用 Qwen4 时按模型文档在 `reasoning-effort` 与 `thinking-budget` 中选择一项。启用推理摘要后，可用 `AssistantMessage.getReasoning()` 读取显示内容。继续对话和工具循环时，把完整的 `AssistantMessage` 放回历史，保留有序 Message Parts 和供应商的不透明负载。

```yaml
spring:
  ai:
    dashscope:
      chat:
        model: qwen4-max
        enable-thinking: true
        reasoning-effort: low
        thinking-display: summarized
        preserve-thinking: true
```

[百炼原生 Qwen API](https://docs.bailian.console.aliyun.com/zh/model-studio/qwen-api-via-dashscope) · [Extensions 模型选路](https://github.com/spring-ai-alibaba/spring-ai-extensions/tree/v2.1.0.1#dashscope-model-routing-and-reasoning)

## 提示词缓存 {#prompt-caching}

支持显式缓存的模型可复用系统提示、长文档或会话中的稳定前缀。HTTP 配置 `spring.ai.dashscope.chat.cache-strategy`，SDK 配置 `spring.ai.dashscope.sdk.chat.cache-strategy`。两种 Options Builder 均支持 `cacheStrategy(DashScopeCacheStrategy.SYSTEM_ONLY)`。

| 策略 | 断点 |
| --- | --- |
| `system-only` | 开头的系统消息之后 |
| `conversation-history` | 系统消息之后，并在最后一条消息前的已有对话中选择断点 |
| `none` | 使用调用方提供的断点，百炼仍可执行隐式缓存 |

例如，把固定业务规则设为系统消息，只缓存这一段。

```java
import com.alibaba.cloud.ai.dashscope.chat.DashScopeCacheStrategy;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;

var response = chatClient.prompt()
    .system(stableInstructions)
    .user("哪些发票需要二次复核？")
    .options(DashScopeChatOptions.builder().cacheStrategy(DashScopeCacheStrategy.SYSTEM_ONLY))
    .call()
    .chatResponse();

var usage = response.getMetadata().getUsage();
Long readTokens = usage.getCacheReadInputTokens();
Long writeTokens = usage.getCacheWriteInputTokens();
```

手动指定位置时，在消息元数据中提供 `cache_control = Map.of("type", "ephemeral")`。同一前缀的模型、业务空间、工具定义顺序及内容需要保持稳定，并满足所选模型的最短缓存长度。流式场景从带有效用量的事件读取缓存读写量。[百炼上下文缓存](https://docs.bailian.console.aliyun.com/zh/model-studio/context-cache)

Qwen4 的 Chat Completions 自动断点及 5 分钟、1 小时 TTL 配置见 [OpenAI 兼容接入](openai-compatible.md#dashscope-qwen4-cache)。

## 原生结构化输出 {#structured-output}

使用 Extensions `2.1.0.1` 的原生 HTTP ChatModel 和支持 JSON Schema 的百炼端点时，调用 `useProviderStructuredOutput()` 将 Schema 随请求发送。

```java
record InvoiceCheck(String item, boolean required) {}

InvoiceCheck check = chatClient.prompt()
    .user("返回第一项发票核对要求")
    .call()
    .entity(InvoiceCheck.class, spec -> spec.useProviderStructuredOutput().validateSchema());
```

需要自定义 Schema 时，用 `DashScopeChatOptions.Builder.outputSchema(schema)`。若所选模型仅支持 JSON 对象模式，由应用完成 Schema 校验和 Java 类型转换。[百炼结构化输出](https://help.aliyun.com/zh/model-studio/qwen-structured-output)

## 多模态输入 {#multimodal}

按 [百炼模型列表](https://docs.bailian.console.aliyun.com/zh/model-studio/models) 选择支持图片、音频或视频的模型。下例向支持图片输入的 `qwen-vl-plus` 提交一张图片。也可为 `Media` 提供模型服务可访问的 URL。

```java
var image = new Media(MimeTypeUtils.IMAGE_PNG, new ClassPathResource("invoice.png"));

String result = chatClient.prompt()
    .user(user -> user.text("读出这张发票的抬头").media(image))
    .options(DashScopeChatOptions.builder().model("qwen-vl-plus"))
    .call()
    .content();
```

音视频输入使用实际文件的 MIME 类型，并选择能处理该类型的模型。图片生成、语音合成和音频转写有对应的独立适配器。[DashScope 多模态](../multimodals/dashscope-multimodal.md)

## HTTP 连接与故障排查 {#http-transport}

`spring.ai.dashscope.chat.http` 配置原生 HTTP starter 的连接池和流式超时。以下默认值适用于 Extensions `2.1.0.1`。

| 属性后缀 | 默认值 |
| --- | --- |
| `max-connections`、`pending-acquire-max-count` | 各 `64` |
| `acquire-timeout`、`connect-timeout` | `2s`、`10s` |
| `max-idle-time`、`max-life-time`、`eviction-interval` | `30s`、`10m`、`15s` |
| `first-chunk-timeout`、`stream-read-timeout`、`request-timeout` | `60s`、`60s`、`5m` |

原生同步读取超时由 `spring.ai.dashscope.read-timeout` 设置，单位为秒。流式总超时覆盖排队和完整响应。默认每次尝试只发送一次 POST。排查认证失败时检查 Key、地域和工作空间。排查首包慢时区分连接池排队、连接建立和模型生成首块所花的时间。

升级到 2.1.0.1 后，先发一条同步请求并完成一次流式请求，再主动断开一次前端订阅。完整流应按服务协议结束；提前断流会作为失败上报。对可能已经被服务端接收的 POST 请求，自动重试应由应用按业务幂等规则决定。已有较大的模型首块延迟时，可先测量分位数，再调整 `first-chunk-timeout`。使用 OpenAI 兼容端点并需要同一套 HTTP 连接管理时，按 [兼容端点示例](openai-compatible.md#dashscope-qwen4-cache) 显式构造。

## 手动构建与底层 API {#low-level-api}

在非 Boot 应用中，引入 `com.alibaba.cloud.ai:spring-ai-alibaba-dashscope` 后可直接构建适配器。需要自定义 HTTP 请求时，通过 `DashScopeApi` 的构建器配置连接，并使用当前版本的 `DashScopeChatApiSpec` 请求类型。

```java
var api = DashScopeApi.builder().apiKey(System.getenv("DASHSCOPE_API_KEY")).build();
var model = DashScopeChatModel.builder()
    .dashScopeApi(api)
    .defaultOptions(DashScopeChatOptions.builder().model("qwen-plus").build())
    .build();

String answer = model.call("请介绍 Spring AI Alibaba");
```

需要在代码中配置 HTTP 连接池时，可把 `DashScopeHttpTransport` 生成的 RestClient 和 WebClient Builder 传给 `DashScopeApi`，并在应用退出时关闭连接池。[DashScopeApi 源码](https://github.com/spring-ai-alibaba/spring-ai-extensions/blob/v2.1.0.1/models/spring-ai-alibaba-dashscope/src/main/java/com/alibaba/cloud/ai/dashscope/api/DashScopeApi.java)

### API Key 管理 {#api-key-management}

需要从密钥服务读取或轮换凭证时，可实现 Spring AI 的 `ApiKey` 并传给 `DashScopeApi.Builder.apiKey(...)`。在应用中复用配置好的模型和连接池。

## 百炼 Decision Model

使用 `org.springframework.ai:spring-ai-starter-model-systemone` 对接百炼 Decision Model。注入 `DecisionModel`，通过 `DecisionPrompt` 提交是非、分类或评分问题。以下为北京业务空间示例，请把地址和模型替换为业务空间支持的值。

```yaml
spring:
  ai:
    model:
      decision: systemone
    systemone:
      api-key: ${DASHSCOPE_API_KEY}
      base-url: https://${BAILIAN_WORKSPACE_ID}.cn-beijing.maas.aliyuncs.com/compatible-mode
      decision:
        model: decision-model-preview
        provider: dashscope
```

[Decision Models 指南](../decision-models/overview.md) · [百炼 Decision Model API](https://help.aliyun.com/en/model-studio/decision-model-api)
