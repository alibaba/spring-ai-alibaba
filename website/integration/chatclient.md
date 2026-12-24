# Chat Client API

在已有的 Spring Boot 应用中，用 `ChatClient` 发起模型请求、调用工具或通过 Advisor 加入会话记忆和检索。先用 [模型选型](chatmodels/comparison.md) 选择 starter，再按 [版本与依赖](/docs/versions) 导入 BOM。需要流程编排、任务暂停与恢复时，可以把同一个 `ChatModel` 提供给 [ReactAgent](/docs/frameworks/agent-framework/tutorials/agents)。

| 需要的结果 | 入口 |
| --- | --- |
| 文本或流式文本 | `call().content()` 或 `stream().content()` |
| 消息、结束原因和用量 | `call().chatResponse()` 或 `stream().chatResponse()` |
| Java 对象 | `call().entity(...)`，按需启用 Schema 校验 |
| RAG 证据与 Advisor 上下文 | `call().chatClientResponse()`，从上下文读取对应 Advisor 写入的数据 |

## 创建 ChatClient

`ChatClient` 使用 `ChatClient.Builder` 对象创建。
您可以为任何 [ChatModel](chatmodels/comparison) Spring Boot 自动配置获取自动配置的 `ChatClient.Builder` 实例，或以编程方式创建一个。

### 使用自动配置的 ChatClient.Builder

在最简单的用例中，Spring AI 提供 Spring Boot 自动配置，为您创建一个原型 `ChatClient.Builder` bean，以便注入到您的类中。
以下是一个简单的示例，展示如何获取对简单用户请求的 `String` 响应。

```java
@RestController
class MyController {

    private final ChatClient chatClient;

    public MyController(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    @GetMapping("/ai")
    String generation(String userInput) {
        return this.chatClient.prompt()
            .user(userInput)
            .call()
            .content();
    }
}
```

在这个简单示例中，用户输入设置用户消息的内容。
`call()` 方法向 AI model 发送请求，`content()` 方法将 AI model 的响应作为 `String` 返回。

### 使用多个 Chat Model

在单个应用程序中，您可能需要使用多个 chat model 的场景包括：

* 为不同类型的任务使用不同的模型（例如，为复杂推理使用强大的模型，为简单任务使用更快、更便宜的模型）
* 当一个 model 服务不可用时实现回退机制
* 对不同的模型或配置进行 A/B 测试
* 根据用户偏好为用户提供模型选择
* 组合专用模型（一个用于代码生成，另一个用于创意内容等）

默认情况下，Spring AI 自动配置单个 `ChatClient.Builder` bean。
但是，您可能需要在应用程序中使用多个 chat model。
以下是处理此场景的方法：

如需完全由应用构建客户端，可以设置 `spring.ai.chat.client.enabled=false`。容器中有多个模型时，分别注入具体类型或使用 `@Qualifier`。

#### 使用单一 Model 类型的多个 ChatClient

本节介绍一个常见用例，您需要创建多个 ChatClient 实例，它们都使用相同的基础 model 类型但具有不同的配置。

```java
// Create ChatClient instances programmatically
ChatModel myChatModel = ... // already autoconfigured by Spring Boot
ChatClient chatClient = ChatClient.create(myChatModel);

// Or use the builder for more control
ChatClient.Builder builder = ChatClient.builder(myChatModel);
ChatClient customChatClient = builder
    .defaultSystem("You are a helpful assistant.")
    .build();
```

#### 不同 Model 类型的 ChatClient

在使用多个 AI model 时，您可以为每个 model 定义单独的 `ChatClient` bean：

```java
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatClientConfig {
    
    @Bean
    public ChatClient openAiChatClient(OpenAiChatModel chatModel) {
        return ChatClient.create(chatModel);
    }
    
    @Bean
    public ChatClient anthropicChatClient(AnthropicChatModel chatModel) {
        return ChatClient.create(chatModel);
    }
}
```

然后，您可以使用 `@Qualifier` 注解将这些 bean 注入到应用程序组件中：

```java

@Configuration
public class ChatClientExample {
    
    @Bean
    CommandLineRunner cli(
            @Qualifier("openAiChatClient") ChatClient openAiChatClient,
            @Qualifier("anthropicChatClient") ChatClient anthropicChatClient) {
        
        return args -> {
            var scanner = new Scanner(System.in);
            ChatClient chat;
            
            // Model selection
            System.out.println("\nSelect your AI model:");
            System.out.println("1. OpenAI");
            System.out.println("2. Anthropic");
            System.out.print("Enter your choice (1 or 2): ");
            
            String choice = scanner.nextLine().trim();
            
            if (choice.equals("1")) {
                chat = openAiChatClient;
                System.out.println("Using OpenAI model");
            } else {
                chat = anthropicChatClient;
                System.out.println("Using Anthropic model");
            }
            
            // Use the selected chat client
            System.out.print("\nEnter your question: ");
            String input = scanner.nextLine();
            String response = chat.prompt(input).call().content();
            System.out.println("ASSISTANT: " + response);
            
            scanner.close();
        };
    }
}
```

#### 多个 OpenAI 兼容的 API 端点

每个端点可以独立构造 `OpenAiChatModel` 和 `ChatClient`。如需同时连接多个服务，可定义多个 Bean 并通过 `@Qualifier` 选择。

```java
ChatModel compatibleModel = OpenAiChatModel.builder()
    .options(OpenAiChatOptions.builder()
        .baseUrl(endpoint)
        .apiKey(apiKey)
        .model(modelName)
        .build())
    .build();

ChatClient compatibleClient = ChatClient.create(compatibleModel);
```

`ChatClient` 的 `.options(...)` 和 `.defaultOptions(...)` 接收选项构建器；用 `ChatModel.call(new Prompt(...))` 直接调用时传入已构建的选项。模型默认配置通过 `ChatModel.getOptions()` 读取。

## ChatClient 流式 API

`ChatClient` 流式 API 允许您使用重载的 `prompt` 方法以三种不同的方式创建 prompt，以启动流式 API：

* `prompt()`：此无参数方法让您开始使用流式 API，允许您构建用户、系统和其他 prompt 部分。

* `prompt(Prompt prompt)`：此方法接受 `Prompt` 参数，允许您传入使用 Prompt 的非流式 API 创建的 `Prompt` 实例。

* `prompt(String content)`：这是一个便捷方法，类似于前一个重载。它接受用户的文本内容。

## ChatClient 响应

`ChatClient` API 提供了多种方式来格式化来自 AI Model 的响应，使用流式 API。

### 返回 ChatResponse

来自 AI model 的响应是由类型 [ChatResponse](https://docs.spring.io/spring-ai/reference/api/chat.html#ChatResponse) 定义的丰富结构。
它包括有关如何生成响应的元数据，还可以包含多个响应，称为 [Generation](https://docs.spring.io/spring-ai/reference/api/chat.html#Generation)s，每个都有自己的元数据。
元数据包括用于创建响应的 token 数量（每个 token 大约相当于 3/4 个单词）。
此信息很重要，因为托管 AI model 根据每个请求使用的 token 数量收费。

以下示例通过在 `call()` 方法后调用 `chatResponse()` 来返回包含元数据的 `ChatResponse` 对象。

```java
ChatResponse chatResponse = chatClient.prompt()
    .user("Tell me a joke")
    .call()
    .chatResponse();
```

### 返回实体

您通常希望返回从返回的 `String` 映射的实体类。
`entity()` 方法提供此功能。

例如，给定 Java record：

```java
record ActorFilms(String actor, List<String> movies) {}
```

您可以使用 `entity()` 方法轻松将 AI model 的输出映射到此 record，如下所示：

```java
ActorFilms actorFilms = chatClient.prompt()
    .user("Generate the filmography for a random actor.")
    .call()
    .entity(ActorFilms.class);
```

还有一个重载的 `entity` 方法，签名 `entity(ParameterizedTypeReference<T> type)`，允许您指定类型，例如泛型 List：

```java
List<ActorFilms> actorFilms = chatClient.prompt()
    .user("Generate the filmography of 5 movies for Tom Hanks and Bill Murray.")
    .call()
    .entity(new ParameterizedTypeReference<List<ActorFilms>>() {});
```

#### 原生结构化输出

随着更多 AI model 原生支持结构化输出，您可以通过在调用 `ChatClient` 时使用 `AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT` advisor 参数来利用此功能。
您可以使用 `ChatClient.Builder` 上的 `defaultAdvisors()` 方法为所有调用全局设置此参数，或按调用设置，如下所示：

```java
ActorFilms actorFilms = chatClient.prompt()
    .advisors(AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT)
    .user("Generate the filmography for a random actor.")
    .call()
    .entity(ActorFilms.class);
```

> **NOTE:** 某些 AI model（如 OpenAI）不原生支持对象数组。
> 在这种情况下，您可以使用 Spring AI 默认的结构化输出转换。

### 流式响应

`stream()` 方法让您获得异步响应，如下所示：

```java

Flux<String> output = chatClient.prompt()
    .user("Tell me a joke")
    .stream()
    .content();
```

您还可以使用 `Flux<ChatResponse> chatResponse()` 方法流式传输 `ChatResponse`。

流式接口可按片段传送文本。在收到完整的 JSON 后再转换。阻塞聚合适用于命令行和同步程序，在 WebFlux 中应使用 Reactor 的 `map` 等操作处理聚合结果。

```java
import org.springframework.ai.converter.BeanOutputConverter;

record CityInfo(String name, String country) {}

var converter = new BeanOutputConverter<>(CityInfo.class);
var result = chatClient.prompt()
    .user(u -> u.text("给出巴黎所在的国家。{format}")
        .param("format", converter.getFormat()))
    .stream()
    .content()
    .collectList()
    .map(chunks -> converter.convert(String.join("", chunks)));
```

同步调用可在支持 JSON Schema 的模型上使用 `entity(CityInfo.class, spec -> spec.useProviderStructuredOutput().validateSchema())`。提供方、输出策略和失败处理参见 [结构化输出](/docs/frameworks/agent-framework/tutorials/structured-output)。

### 读取有序消息片段 {#message-parts}

`AssistantMessage.getParts()` 可用于处理有序的文本、媒体、推理和工具片段。`getText()` 适合界面上的文字展示。继续对话时保留完整的消息及其顺序，推理签名和其他提供方负载也会随片段回放。流式的部分工具参数只用于展示，收到完整工具调用后再执行。 [多模态消息](multimodals/multimodality.md) · [工具执行](toolcalls/tool-calls.md)

## Prompt 模板

`ChatClient` 流式 API 允许您提供用户和系统文本作为模板，其中包含在运行时替换的变量。

```java
String answer = ChatClient.create(chatModel).prompt()
    .user(u -> u
            .text("Tell me the names of 5 movies whose soundtrack was composed by {composer}")
            .param("composer", "John Williams"))
    .call()
    .content();
```

在内部，ChatClient 使用 `PromptTemplate` 类来处理用户和系统文本，并使用给定的 `TemplateRenderer` 实现将变量替换为运行时提供的值。
默认情况下，Spring AI 使用 `StTemplateRenderer` 实现，它基于 Terence Parr 开发的开源 [StringTemplate](https://www.stringtemplate.org/) 引擎。

Spring AI 还提供了一个 `NoOpTemplateRenderer`，用于不需要模板处理的情况。

> **NOTE:** 直接在 `ChatClient` 上配置的 `TemplateRenderer`（通过 `.templateRenderer()`）仅适用于在 `ChatClient` 构建器链中直接定义的 prompt 内容（例如，通过 `.user()`、`.system()`）。
> 它*不会*影响 [Advisors](rag/retrieval-augmented-generation#questionansweradvisor)（如 `QuestionAnswerAdvisor`）内部使用的模板，它们有自己的模板自定义机制（请参阅 [自定义 Advisor 模板](rag/retrieval-augmented-generation#custom-template)）。

如果您想使用不同的模板引擎，可以直接向 ChatClient 提供 `TemplateRenderer` 接口的自定义实现。您也可以继续使用默认的 `StTemplateRenderer`，但使用自定义配置。

例如，默认情况下，模板变量由 `{}` 语法标识。
如果您计划在 prompt 中包含 JSON，您可能希望使用不同的语法以避免与 JSON 语法冲突。例如，您可以使用 `<` 和 `>` 分隔符。

```java
String answer = ChatClient.create(chatModel).prompt()
    .user(u -> u
            .text("Tell me the names of 5 movies whose soundtrack was composed by <composer>")
            .param("composer", "John Williams"))
    .templateRenderer(StTemplateRenderer.builder().startDelimiterToken('<').endDelimiterToken('>').build())
    .call()
    .content();
```

## call() 返回值

在 `ChatClient` 上指定 `call()` 方法后，响应类型有几种不同的选项。

* `String content()`：返回响应的 String 内容
* `ChatResponse chatResponse()`：返回包含多个 generations 以及响应元数据的 `ChatResponse` 对象，例如用于创建响应的 token 数量。
* `ChatClientResponse chatClientResponse()`：返回包含 `ChatResponse` 对象和 ChatClient 执行上下文的 `ChatClientResponse` 对象，让您可以访问在执行 advisors 期间使用的其他数据（例如，在 RAG 流程中检索到的相关文档）。
* `entity()` 返回 Java 类型
** `entity(ParameterizedTypeReference<T> type)`：用于返回 `Collection` 实体类型。
** `entity(Class<T> type)`：用于返回特定实体类型。
** `entity(StructuredOutputConverter<T> structuredOutputConverter)`：用于指定 `StructuredOutputConverter` 实例以将 `String` 转换为实体类型。
* `responseEntity()` 返回 `ChatResponse` 和 Java 类型。当您需要在单个调用中访问完整的 AI model 响应（包含元数据和 generations）和结构化输出实体时，这很有用。
** `responseEntity(Class<T> type)`：用于返回包含完整 `ChatResponse` 对象和特定实体类型的 `ResponseEntity`。
** `responseEntity(ParameterizedTypeReference<T> type)`：用于返回包含完整 `ChatResponse` 对象和 `Collection` 实体类型的 `ResponseEntity`。
** `responseEntity(StructuredOutputConverter<T> structuredOutputConverter)`：用于返回包含完整 `ChatResponse` 对象和使用指定 `StructuredOutputConverter` 转换的实体的 `ResponseEntity`。

您也可以调用 `stream()` 方法而不是 `call()`。

> **NOTE:** 调用 `call()` 方法实际上不会触发 AI model 执行。相反，它只是指示 Spring AI 是否使用同步或流式调用。
> 实际的 AI model 调用发生在调用 `content()`、`chatResponse()` 和 `responseEntity()` 等方法时。

## stream() 返回值

在 `ChatClient` 上指定 `stream()` 方法后，响应类型有几个选项：

* `Flux<String> content()`：返回 AI model 正在生成的字符串的 `Flux`。
* `Flux<ChatResponse> chatResponse()`：返回包含响应附加元数据的 `ChatResponse` 对象的 `Flux`。
* `Flux<ChatClientResponse> chatClientResponse()`：返回包含 `ChatResponse` 对象和 ChatClient 执行上下文的 `ChatClientResponse` 对象的 `Flux`，让您可以访问在执行 advisors 期间使用的其他数据（例如，在 RAG 流程中检索到的相关文档）。

## 消息元数据

ChatClient 支持向用户和系统消息添加元数据。
元数据提供有关消息的附加上下文和信息，可供 AI model 或下游处理使用。

### 向用户消息添加元数据

您可以使用 `metadata()` 方法向用户消息添加元数据：

```java
// Adding individual metadata key-value pairs
String response = chatClient.prompt()
    .user(u -> u.text("What's the weather like?")
        .metadata("messageId", "msg-123")
        .metadata("userId", "user-456")
        .metadata("priority", "high"))
    .call()
    .content();

// Adding multiple metadata entries at once
Map<String, Object> userMetadata = Map.of(
    "messageId", "msg-123",
    "userId", "user-456",
    "timestamp", System.currentTimeMillis()
);

String response = chatClient.prompt()
    .user(u -> u.text("What's the weather like?")
        .metadata(userMetadata))
    .call()
    .content();
```

### 向系统消息添加元数据

同样，您可以向系统消息添加元数据：

```java
// Adding metadata to system messages
String response = chatClient.prompt()
    .system(s -> s.text("You are a helpful assistant.")
        .metadata("version", "1.0")
        .metadata("model", "gpt-4"))
    .user("Tell me a joke")
    .call()
    .content();
```

### 默认元数据支持

您还可以在 ChatClient 构建器级别配置默认元数据：

```java
@Configuration
class Config {
    @Bean
    ChatClient chatClient(ChatClient.Builder builder) {
        return builder
            .defaultSystem(s -> s.text("You are a helpful assistant")
                .metadata("assistantType", "general")
                .metadata("version", "1.0"))
            .defaultUser(u -> u.text("Default user context")
                .metadata("sessionId", "default-session"))
            .build();
    }
}
```

### 元数据验证

ChatClient 验证元数据以确保数据完整性：

* 元数据键不能为 null 或空
* 元数据值不能为 null
* 传递 Map 时，键和值都不能包含 null 元素

```java
// This will throw an IllegalArgumentException
chatClient.prompt()
    .user(u -> u.text("Hello")
        .metadata(null, "value"))  // Invalid: null key
    .call()
    .content();

// This will also throw an IllegalArgumentException
chatClient.prompt()
    .user(u -> u.text("Hello")
        .metadata("key", null))    // Invalid: null value
    .call()
    .content();
```

### 访问元数据

元数据包含在生成的 UserMessage 和 SystemMessage 对象中，可以通过消息的 `getMetadata()` 方法访问。
这在处理 advisors 中的消息或检查对话历史时特别有用。

## 使用默认值

在 `@Configuration` 类中使用默认系统文本创建 `ChatClient` 可以简化运行时代码。
通过设置默认值，您只需要在调用 `ChatClient` 时指定用户文本，从而无需在运行时代码路径中为每个请求设置系统文本。

### 默认系统文本

在以下示例中，我们将配置系统文本以始终以海盗的声音回复。
为了避免在运行时代码中重复系统文本，我们将在 `@Configuration` 类中创建一个 `ChatClient` 实例。

```java
@Configuration
class Config {

    @Bean
    ChatClient chatClient(ChatClient.Builder builder) {
        return builder.defaultSystem("You are a friendly chat bot that answers question in the voice of a Pirate")
                .build();
    }

}
```

以及调用它的 `@RestController`：

```java
@RestController
class AIController {

	private final ChatClient chatClient;

	AIController(ChatClient chatClient) {
		this.chatClient = chatClient;
	}

	@GetMapping("/ai/simple")
	public Map<String, String> completion(@RequestParam(value = "message", defaultValue = "Tell me a joke") String message) {
		return Map.of("completion", this.chatClient.prompt().user(message).call().content());
	}
}
```

通过 curl 调用应用程序端点时，结果是：

```bash
❯ curl localhost:8080/ai/simple
{"completion":"Why did the pirate go to the comedy club? To hear some arrr-rated jokes! Arrr, matey!"}
```

### 带参数的默认系统文本

在以下示例中，我们将在系统文本中使用占位符，以便在运行时而不是设计时指定完成的声音。

```java
@Configuration
class Config {

    @Bean
    ChatClient chatClient(ChatClient.Builder builder) {
        return builder.defaultSystem("You are a friendly chat bot that answers question in the voice of a {voice}")
                .build();
    }

}
```

```java
@RestController
class AIController {
	private final ChatClient chatClient;

	AIController(ChatClient chatClient) {
		this.chatClient = chatClient;
	}

	@GetMapping("/ai")
	Map<String, String> completion(@RequestParam(value = "message", defaultValue = "Tell me a joke") String message, String voice) {
		return Map.of("completion",
				this.chatClient.prompt()
						.system(sp -> sp.param("voice", voice))
						.user(message)
						.call()
						.content());
	}

}
```

通过 httpie 调用应用程序端点时，结果是：

```bash
http localhost:8080/ai voice=='Robert DeNiro'
{
    "completion": "You talkin' to me? Okay, here's a joke for ya: Why couldn't the bicycle stand up by itself? Because it was two tired! Classic, right?"
}
```

### 其他默认值

在 `ChatClient.Builder` 级别，您可以指定默认 prompt 配置。

* `defaultOptions(ChatOptions chatOptions)`：传入 `ChatOptions` 类中定义的便携选项或模型特定选项，例如 `OpenAiChatOptions` 中的选项。
有关模型特定 `ChatOptions` 实现的更多信息，请参阅 JavaDocs。

* `defaultFunction(String name, String description, java.util.function.Function<I, O> function)`：`name` 用于在用户文本中引用函数。
`description` 解释函数的用途，帮助 AI model 选择正确的函数以获得准确的响应。
`function` 参数是 model 在必要时将执行的 Java 函数实例。

* `defaultFunctions(String... functionNames)`：应用程序上下文中定义的 `java.util.Function` 的 bean 名称。

* `defaultUser(String text)`、`defaultUser(Resource text)`、`defaultUser(Consumer<UserSpec> userSpecConsumer)`：这些方法让您定义用户文本。
`Consumer<UserSpec>` 允许您使用 lambda 指定用户文本和任何默认参数。

* `defaultAdvisors(Advisor... advisor)`：Advisors 允许修改用于创建 `Prompt` 的数据。
`QuestionAnswerAdvisor` 实现通过将 prompt 附加与用户文本相关的上下文信息来启用 `Retrieval Augmented Generation` 模式。

* `defaultAdvisors(Consumer<AdvisorSpec> advisorSpecConsumer)`：此方法允许您定义一个 `Consumer` 以使用 `AdvisorSpec` 配置多个 advisors。Advisors 可以修改用于创建最终 `Prompt` 的数据。
`Consumer<AdvisorSpec>` 让您指定一个 lambda 来添加 advisors，例如 `QuestionAnswerAdvisor`，它通过基于用户文本将 prompt 附加相关上下文信息来支持 `Retrieval Augmented Generation`。

您可以使用不带 `default` 前缀的相应方法在运行时覆盖这些默认值。

* `options(ChatOptions chatOptions)`

* `function(String name, String description,
java.util.function.Function<I, O> function)`

* `functions(String... functionNames)`

* `user(String text)`、`user(Resource text)`、`user(Consumer<UserSpec> userSpecConsumer)`

* `advisors(Advisor... advisor)`

* `advisors(Consumer<AdvisorSpec> advisorSpecConsumer)`

## Advisors

[Advisors API](rag/retrieval-augmented-generation) 提供了一种灵活而强大的方式来拦截、修改和增强 Spring 应用程序中的 AI 驱动交互。

在使用用户文本调用 AI model 时，一个常见模式是将 prompt 附加或增强上下文数据。

此上下文数据可以是不同类型。常见类型包括：

* **您自己的数据**：这是 AI model 未训练过的数据。
即使 model 见过类似的数据，附加的上下文数据在生成响应时也会优先考虑。

* **对话历史**：chat model 的 API 是无状态的。
如果您告诉 AI model 您的名字，它不会在后续交互中记住它。
对话历史必须随每个请求发送，以确保在生成响应时考虑先前的交互。

### ChatClient 中的 Advisor 配置

ChatClient 流式 API 提供了一个 `AdvisorSpec` 接口用于配置 advisors。
此接口提供添加参数、一次设置多个参数以及向链中添加一个或多个 advisors 的方法。

```java
interface AdvisorSpec {
    AdvisorSpec param(String k, Object v);
    AdvisorSpec params(Map<String, Object> p);
    AdvisorSpec advisors(Advisor... advisors);
    AdvisorSpec advisors(List<Advisor> advisors);
}
```

> **IMPORTANT:** 将 advisors 添加到链中的顺序至关重要，因为它决定了它们的执行顺序。
> 每个 advisor 以某种方式修改 prompt 或上下文，一个 advisor 所做的更改会传递给链中的下一个。

```java
ChatClient.builder(chatModel)
    .build()
    .prompt()
    .advisors(
        SessionMemoryAdvisor.builder(sessionService).build(),
        QuestionAnswerAdvisor.builder(vectorStore).build()
    )
    .advisors(spec -> spec.param(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY, sessionId))
    .user(userText)
    .call()
    .content();
```

在此配置中，`SessionMemoryAdvisor` 将首先执行，将对话历史添加到 prompt。
然后，`QuestionAnswerAdvisor` 将基于用户的问题和添加的对话历史执行搜索，可能提供更相关的结果。

[了解 Question Answer Advisor](rag/retrieval-augmented-generation#questionansweradvisor)

### Retrieval Augmented Generation

请参阅 [Retrieval Augmented Generation](rag/retrieval-augmented-generation) 指南。

### 日志记录

`SimpleLoggerAdvisor` 是一个记录 `ChatClient` 的 `request` 和 `response` 数据的 advisor。
这对于调试和监控您的 AI 交互很有用。

> **TIP:** Spring AI 支持 LLM 和向量存储交互的可观测性。
> 请参阅 [可观测性](https://docs.spring.io/spring-ai/reference/observability/index.html) 指南以获取更多信息。

要启用日志记录，请在创建 ChatClient 时将 `SimpleLoggerAdvisor` 添加到 advisor 链中。
建议将其添加到链的末尾：

```java
ChatResponse response = ChatClient.create(chatModel).prompt()
        .advisors(new SimpleLoggerAdvisor())
        .user("Tell me a joke?")
        .call()
        .chatResponse();
```

要查看日志，请将 advisor 包的日志级别设置为 `DEBUG`：

```
logging.level.org.springframework.ai.chat.client.advisor=DEBUG
```

将此添加到您的 `application.properties` 或 `application.yaml` 文件中。

您可以使用以下构造函数自定义从 `AdvisedRequest` 和 `ChatResponse` 记录的数据：

```java
SimpleLoggerAdvisor(
    Function<ChatClientRequest, String> requestToString,
    Function<ChatResponse, String> responseToString,
    int order
)
```

使用示例：

```java
SimpleLoggerAdvisor customLogger = new SimpleLoggerAdvisor(
    request -> "Custom request: " + request.prompt().getUserMessage(),
    response -> "Custom response: " + response.getResult(),
    0
);
```

这允许您根据特定需求定制记录的信息。

> **TIP:** 在生产环境中记录敏感信息时要小心。

## Session Memory

每次请求前由应用根据已认证身份解析会话 ID。升级已有应用时，先选一条包含工具调用的旧会话导入，再用同一会话 ID 发送后续问题，确认能够读取此前的消息。需要保存 Graph 执行位置、暂停或分叉时，使用 [Graph 检查点](/docs/frameworks/graph-core/core/persistence)。

Spring AI 2.1 将 `ChatMemory` 标记为废弃。新项目可以引入 `org.springframework.ai:spring-ai-session-advisor`，通过 `SessionMemoryAdvisor` 读取并保存会话历史，按需添加负责轮次边界和压缩的 `SessionTurnAdvisor`。每次请求传入唯一且稳定的会话 ID。已有应用应按迁移指南将历史映射到 Session 事件仓库。

### DashScope Session Memory

添加 `com.alibaba.cloud.ai:spring-ai-alibaba-starter-model-chat-memory`，开启 `spring.ai.alibaba.session.enabled=true`。在没有配置其他仓库时，starter 提供内存仓库。持久化时可加 Spring AI 的 `spring-ai-starter-model-session-jdbc`，并按部署环境初始化会话表。

```java
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.session.advisor.SessionAdvisors;

var toolAdvisor = ToolCallingAdvisor.builder()
    .toolCallingManager(toolCallingManager)
    .disableInternalConversationHistory()
    .build();

ChatClient client = chatClientBuilder
    .defaultAdvisors(SessionAdvisors.builder(sessionService).build())
    .defaultAdvisors(toolAdvisor)
    .build();

ChatResponse reply = client.prompt()
    .user(question)
    .tools(lookupCallback)
    .advisors(SessionAdvisors.session(sessionId))
    .call()
    .chatResponse();
```

同一用户请求可能在暂停前已执行其他工具。将 Session Advisor 保持在工具循环内并让它负责历史，能保存这些较早的调用和结果。恢复时从 `sessionService.getMessages(sessionId)` 重建管理器所需的 Prompt，并附上当前获准使用的回调。

迁移已有历史时，用 `LegacyChatMemorySessionImporter.importConversation(repository, conversationId, target)`，其中 `target` 是提供显式会话 ID 的 `CreateSessionRequest`。同一来源和目标可以重试导入。工具确认恢复时，用同一会话 ID 发送新生成的工具结果消息。

[DashScope 工具执行与恢复](toolcalls/tool-calls.md#调用确认与恢复) · [Extensions Session Memory 配置](https://github.com/spring-ai-alibaba/spring-ai-extensions/tree/v2.1.0.1#chatmemory)

[Session Memory 参考](https://docs.spring.io/spring-ai/reference/api/session.html) · [ChatMemory 迁移](https://docs.spring.io/spring-ai/reference/upgrade-notes.html)

## 处理内容过滤与用量

Spring AI 2.1 的 `ChatGenerationMetadata.getFinishReasonCategory()` 可用于判断生成是完成、截断、进入工具调用还是被过滤。需要服务特有细节时，再读取原始结束原因。使用结构化输出的 `entity(...)` 时，可捕获 `ContentFilteredException` 并转换为应用的拒绝响应。由 Advisor 产生的 `GuardrailRefusalException` 同样会进入这条路径。

```java
import org.springframework.ai.chat.client.ContentFilteredException;

try {
    return chatClient.prompt().user(input).call().entity(OrderSummary.class);
}
catch (ContentFilteredException ex) {
    return OrderSummary.filtered();
}
```

从 `ChatResponse.getMetadata().getUsage()` 可读取提供方返回的用量。一次工具调用循环可能包含多轮模型请求，`ToolCallingAdvisor` 会累计这些轮次的用量。应用级的调用、延迟、模型和 token 指标可通过 Micrometer 接入。Spring AI 2.1 同样支持跟踪 Decision Model、图像、部分语音与转录模型。详见 [用量处理](https://docs.spring.io/spring-ai/reference/api/usage-handling.html) 和 [可观测性](https://docs.spring.io/spring-ai/reference/observability/index.html)。

## 实现说明 {#implementation-notes}

`ChatClient` 中命令式和响应式编程模型的结合使用是 API 的一个独特方面。
通常，应用程序要么是响应式的，要么是命令式的，但不是两者兼而有之。

* 在自定义 Model 实现的 HTTP 客户端交互时，必须配置 RestClient 和 WebClient。

> **IMPORTANT:**
> 由于 Spring Boot 3.4 中的一个 bug，必须设置 "spring.http.client.factory=jdk" 属性。
> 否则，它默认设置为 "reactor"，这会破坏某些 AI 工作流，如 ImageModel。

* 流式传输仅通过响应式堆栈支持。
因此，命令式应用程序必须包含响应式堆栈（例如 spring-boot-starter-webflux）。
* 非流式传输仅通过 Servlet 堆栈支持。
因此，响应式应用程序必须包含 Servlet 堆栈（例如 spring-boot-starter-web），并期望某些调用是阻塞的。
* Tool calling 是命令式的，导致阻塞工作流。
这也会导致部分/中断的 Micrometer 观察（例如，ChatClient spans 和 tool calling spans 未连接，第一个因此保持不完整）。
* 内置 advisors 对标准调用执行阻塞操作，对流式调用执行非阻塞操作。
用于 advisor 流式调用的 Reactor Scheduler 可以通过每个 Advisor 类上的 Builder 进行配置。
