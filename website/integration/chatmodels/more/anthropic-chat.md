# Anthropic Claude Chat

Spring AI 2.1 的 `AnthropicChatModel` 使用 Anthropic Java SDK 3.x。它支持同步和流式聊天、工具调用、提示词缓存，以及适配型号上的扩展思考和结构化输出。

## 安装与首次调用

在 [Spring AI BOM](/docs/versions) 下添加 starter。

```xml
<dependency>
  <groupId>org.springframework.ai</groupId>
  <artifactId>spring-ai-starter-model-anthropic</artifactId>
</dependency>
```

设置 `ANTHROPIC_API_KEY`，再配置模型与输出上限。

```yaml
spring:
  ai:
    model:
      chat: anthropic
    anthropic:
      api-key: ${ANTHROPIC_API_KEY}
      timeout: 60s
      chat:
        model: claude-haiku-4-5
        max-tokens: 2048
```

从容器注入 `ChatClient.Builder` 后构造客户端。`options(...)` 接收 Builder，并覆盖当前请求的选项。切换到自有 Anthropic 兼容端点时，配置 `spring.ai.anthropic.base-url` 及该服务的 Key 和模型 ID。

```java
var chatClient = chatClientBuilder.build();

ChatResponse response = chatClient.prompt()
    .user("将这条工单归纳为一个标题")
    .options(AnthropicChatOptions.builder().maxTokens(256))
    .call()
    .chatResponse();

Flux<String> text = chatClient.prompt().user("列出三个排障步骤").stream().content();
```

需要工具、结束状态和用量时，使用 `chatResponse()` 或 `stream().chatResponse()`。`spring.ai.anthropic.timeout` 是共享 SDK 客户端的默认超时，也可在请求中用 `AnthropicChatOptions.Builder.timeout(Duration)` 覆盖。[Spring AI Anthropic Chat 参考](https://docs.spring.io/spring-ai/reference/api/chat/anthropic-chat.html)

## 提示词缓存 {#prompt-caching}

可通过 `spring.ai.anthropic.chat.cache-options.strategy=SYSTEM_ONLY` 配置默认策略，或在 Java 中构建 `AnthropicCacheOptions`。根据需要稳定复用的前缀选取策略。缓存断点数受 Anthropic 的单请求上限约束。

| `AnthropicCacheStrategy` | 适用的稳定内容 |
| --- | --- |
| `NONE` | 默认不加显式断点 |
| `SYSTEM_ONLY` | 系统消息及引用文档 |
| `TOOLS_ONLY` | 工具定义 |
| `SYSTEM_AND_TOOLS` | 系统消息、引用文档与工具定义 |
| `CONVERSATION_HISTORY` | 到当前问题之前为止的对话前缀 |

```java
import org.springframework.ai.anthropic.AnthropicCacheOptions;
import org.springframework.ai.anthropic.AnthropicCacheStrategy;
import org.springframework.ai.anthropic.AnthropicCacheTtl;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.messages.MessageType;

var cacheOptions = AnthropicCacheOptions.builder()
    .strategy(AnthropicCacheStrategy.SYSTEM_ONLY)
    .messageTypeTtl(MessageType.SYSTEM, AnthropicCacheTtl.ONE_HOUR)
    .build();

ChatResponse response = chatClient.prompt()
    .system(stableInstructions)
    .user("从这些规则中找出审批条件")
    .options(AnthropicChatOptions.builder().cacheOptions(cacheOptions))
    .call()
    .chatResponse();

var usage = response.getMetadata().getUsage();
Long readTokens = usage.getCacheReadInputTokens();
Long writeTokens = usage.getCacheWriteInputTokens();
```

`stableInstructions` 是每次请求都相同并满足模型缓存长度要求的指令。通过缓存读写量验证是否命中。构建器也支持 5 分钟 TTL、按消息类型设置最短内容长度，以及通过 `multiBlockSystemCaching(true)` 把多条系统消息分块。[Anthropic Prompt Caching](https://docs.anthropic.com/en/docs/build-with-claude/prompt-caching)

## 工具与扩展思考 {#thinking}

通过 `ChatClient.tools(...)` 注册本地工具，由工具 Advisor 或 Agent 执行。Anthropic 的网页搜索与 Skills 由服务端执行，需由目标模型支持。使用支持扩展思考的模型时，可按其能力选择 `thinkingAdaptive()` 或 `thinkingEnabled(budgetTokens)`。显式预算须至少为 1024，且小于 `maxTokens`。

```java
var options = AnthropicChatOptions.builder()
    .model("claude-sonnet-4-6")
    .maxTokens(4096)
    .thinkingAdaptive();

var response = chatClient.prompt().user("分析两种部署策略的权衡")
    .options(options)
    .call()
    .chatResponse();
```

展示时读取 `AssistantMessage.getReasoning()` 的可读内容。继续对话和工具循环时保留整个 `AssistantMessage`，以便重放有序内容块及其中的思考签名。[工具调用](../../toolcalls/tool-calls.md) · [会话记忆](../../chatclient.md#session-memory)

## 多模态与结构化输出 {#multimodal}

支持的 Claude 模型可接收通过 `Media` 附加的图像或 PDF。PDF 引用需要 Anthropic 专用的 citation document 选项。以下示例提交一份 PDF。

```java
String summary = chatClient.prompt()
    .user(user -> user.text("总结这份合同的交付义务")
        .media(MimeTypeUtils.parseMimeType("application/pdf"), new ClassPathResource("contract.pdf")))
    .call()
    .content();
```

## 原生结构化输出 {#structured-output}

对支持原生 JSON Schema 的 Claude 模型，可在 `.call().entity(MyType.class, spec -> spec.useProviderStructuredOutput())` 启用原生路径，或通过 `AnthropicChatOptions.Builder.outputSchema(schema)` 提交自定义 Schema。选定模型后核对结构化输出与工具的组合限制。[Spring AI 原生结构化输出](https://docs.spring.io/spring-ai/reference/api/structured-output/native.html)

## 迁移已有应用

原 starter 和 `AnthropicChatModel` 仍可使用。手动创建时，可提供 Anthropic SDK 客户端，或使用 `AnthropicChatModel.builder().options(options).build()`。使用旧 `AnthropicApi` 类型的代码应改为模型选项或 SDK 类型。迁移时检查 SDK 重试和超时配置、默认输出上限，以及模型接受的采样参数。[Spring AI Anthropic Java SDK 迁移指南](https://docs.spring.io/spring-ai/reference/api/chat/anthropic-migration.html)

已有成本统计如果手工把缓存读写加到 `Usage.getPromptTokens()` 上，升级到 2.1 后删除这次加总。该值已包含缓存输入 Token，独立的缓存读写字段可继续用于明细。 [Spring AI 2.1 升级说明](https://docs.spring.io/spring-ai/reference/upgrade-notes.html#upgrading-to-2-1-0)
