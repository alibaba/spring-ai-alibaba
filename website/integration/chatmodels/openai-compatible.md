---
sidebar_position: 5
---

# OpenAI 兼容模型

对于提供 Chat Completions 接口的服务，使用 Spring AI 的 `OpenAiChatModel`。兼容程度由服务和模型决定。连接前确认接口路径、认证方式、模型 ID，以及流式、工具调用和媒体的支持情况。

## 通用配置

从 [Spring AI BOM](/docs/versions) 引入 `org.springframework.ai:spring-ai-starter-model-openai`。使用服务方公布的 API 基地址。例如，包含 `/v1` 的服务地址以 `/v1` 结尾，完整的 `/chat/completions` 请求路径由客户端构造。聊天专属连接项可与应用内其他模型分开。

```yaml
spring:
  ai:
    model:
      chat: openai
      embedding: none
    openai:
      chat:
        api: chat-completions
        base-url: ${CHAT_BASE_URL}
        api-key: ${CHAT_API_KEY}
        model: ${CHAT_MODEL}
```

注入 `ChatClient.Builder` 后，使用常规的同步或流式接口。若兼容服务还提供 Embeddings，在其独立配置和模型选择器中启用即可。

```java
String answer = chatClientBuilder.build().prompt()
    .user("列出三个核对账单的步骤")
    .call()
    .content();
```

## 百炼、DeepSeek 与本地服务

| 服务 | API 基地址示例 | 模型选择 |
| --- | --- | --- |
| 百炼华北 2（北京） | `https://dashscope.aliyuncs.com/compatible-mode/v1` | 例如 `qwen-plus`，其他地域按业务空间配置 |
| DeepSeek | `https://api.deepseek.com` | 使用 DeepSeek 当前目录中的模型 ID |
| vLLM | `http://localhost:8000/v1` | 使用服务器实际提供的模型 ID |
| Ollama | `http://localhost:11434/v1` | 使用已经拉取的模型标签 |

需要原生选路、推理回放或专用 Spring AI Alibaba 选项时，参考 [DashScope 原生接口](dashScope.md)；使用 Spring AI 的专用 DeepSeek 适配器时参考 [DeepSeek Chat](deepseek-chat.md)。

## 百炼 Qwen4 自动提示词缓存 {#dashscope-qwen4-cache}

在 Extensions `2.1.0.1` 中，可使用 `DashScopeCompatibleChatModel` 为兼容端点管理连接。下例启用 Qwen4 自动断点并设置一小时 TTL。应用应复用模型和连接池，并在关闭时释放连接池。

```java
import com.alibaba.cloud.ai.dashscope.api.DashScopeCompatibleChatModel;
import com.alibaba.cloud.ai.dashscope.api.DashScopeHttpTransport;
import org.springframework.ai.openai.OpenAiChatOptions;

var transport = new DashScopeHttpTransport(DashScopeHttpTransport.Settings.defaults());
var options = OpenAiChatOptions.builder()
    .apiKey(System.getenv("DASHSCOPE_API_KEY"))
    .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
    .model("qwen4-max")
    .streamUsage(true)
    .build();
var cachedOptions = DashScopeCompatibleChatModel.withAutomaticPromptCache(
    options, DashScopeCompatibleChatModel.PromptCacheTtl.ONE_HOUR);
var model = DashScopeCompatibleChatModel.builder(cachedOptions, transport).build();
```

这个示例使用 `com.alibaba.cloud.ai:spring-ai-alibaba-dashscope` 和 `org.springframework.ai:spring-ai-openai`。可选择 `FIVE_MINUTES`。该方法通过 `extraBody` 设置请求顶层的 `prompt_cache_options`。没有使用 Extensions 连接池的应用，也可按接口约定传入同一个 JSON 对象。流式核对命中时，保留请求的用量选项，并读取包含用量的末尾事件。原生 HTTP 和 SDK 的策略见 [DashScope 提示词缓存](dashScope.md#prompt-caching)。[百炼 Qwen4 缓存协议](https://docs.bailian.console.aliyun.com/zh/model-studio/explicit-cache-qwen4)

## 扩展字段与故障排查

- `OpenAiChatOptions.Builder.extraBody(Map)` 将服务支持的扩展字段写入请求顶层。可用它配置 vLLM 的采样选项或百炼的特有参数。
- 遇到 404 时，检查基地址是否包含服务要求的前缀、是否重复附加 `/chat/completions`、模型 ID 是否等于实际部署名。
- 遇到 400 时，逐项核对 JSON Schema、工具和采样参数。若服务拒绝回传 `reasoning_content`，可设置 `spring.ai.openai.chat.replay-reasoning-content=false`。
- 如果只支持 Chat Completions，保持 `spring.ai.openai.chat.api=chat-completions`。[OpenAI Chat Completions](openai-chat.md) · [Spring AI 兼容端点参考](https://docs.spring.io/spring-ai/reference/api/chat/openai-chat.html#openai-compatible-servers)
