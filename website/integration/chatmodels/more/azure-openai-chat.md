# Azure OpenAI / Microsoft Foundry

Spring AI 2.1 通过 OpenAI starter 访问在 Azure OpenAI 或 Microsoft Foundry 部署的 OpenAI 模型。先创建模型部署，再从部署详情获取资源端点和部署名称。

## 安装与配置

按 [版本与依赖](/docs/versions) 导入 Spring AI BOM，并添加 `org.springframework.ai:spring-ai-starter-model-openai`。以下示例使用 Azure OpenAI v1 端点和 Key。

```yaml
spring:
  ai:
    model:
      chat: openai
    openai:
      microsoft-foundry: true
      base-url: ${AZURE_OPENAI_ENDPOINT}
      api-key: ${AZURE_OPENAI_API_KEY}
      chat:
        model: ${AZURE_OPENAI_DEPLOYMENT}
```

将 `AZURE_OPENAI_ENDPOINT` 设为服务提供的 v1 地址，例如 `https://my-resource.openai.azure.com/openai/v1`。`AZURE_OPENAI_DEPLOYMENT` 是 Azure 中的部署名称。应用可注入 `ChatClient.Builder`，沿用 [同步、流式和工具调用](../openai-chat.md#chat-options) 的用法。若使用 Azure 的部署路径模式，把 `base-url` 设为资源地址，并使用 `spring.ai.openai.microsoft-deployment-name` 指定部署。遇到 404 时核对端点模式、资源和部署名称是否匹配。

## Microsoft Entra 身份认证

添加 `com.azure:azure-identity`，用 `AzureOpenAiCredentials.from(TokenCredential)` 为 `OpenAiChatOptions` 提供凭证。例如，可用 `DefaultAzureCredentialBuilder.managedIdentityClientId(...)` 指定用户分配的托管身份。使用 [手动构建](../openai-chat.md#low-level-api) 的方式将这些选项交给模型，同时保留 Foundry 标志、端点和部署配置。

## 迁移已有应用

将 `spring-ai-starter-model-azure-openai` 替换为 `spring-ai-starter-model-openai`，用 `OpenAiChatModel` 和 `OpenAiChatOptions` 替换 Azure 专用类型，并将连接与模型属性迁入 `spring.ai.openai`。需要启用 Responses 时，核对部署是否支持所选模型和服务端能力，再参见 [Responses API](../openai-responses.md)。

[Spring AI Azure 集成参考](https://docs.spring.io/spring-ai/reference/api/chat/azure-openai-chat.html) · [Azure OpenAI v1 API](https://learn.microsoft.com/en-us/azure/ai-foundry/openai/api-version-lifecycle)
