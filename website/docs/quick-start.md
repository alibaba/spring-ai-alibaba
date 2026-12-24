---
title: 快速开始
description: 用 Spring AI Alibaba 2.1.0.1、百炼模型和一个本地工具运行第一个 ReactAgent。
keywords: [ReactAgent, 快速开始, Spring AI Alibaba, Agent Framework, DashScope, 工具调用]
---

# ReactAgent 快速开始

运行一个查询库存的命令行 Agent。你会看到模型调用 Java 工具查询 `SKU-42`，然后用工具返回的库存给出回答。

## 1. 准备环境

- JDK 17 或更高版本，Maven 3.8 或更高版本。
- 百炼 API Key。确保工作空间可以调用示例使用的 `qwen-plus`。 [百炼控制台](https://bailian.console.aliyun.com/)
- 本例使用 Spring AI Alibaba 和 Extensions `2.1.0.1`、Spring AI `2.1.0` 和 Spring Boot `4.2.0` 的依赖管理。 [版本与依赖](/docs/versions)

## 2. 创建 Maven 项目

在一个空目录下创建 `pom.xml`。程序直接构造模型客户端，通过 Java `main` 运行。

```xml title="pom.xml"
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>4.2.0</version>
    <relativePath/>
  </parent>
  <groupId>example</groupId>
  <artifactId>agent-quickstart</artifactId>
  <version>1.0.0</version>

  <properties>
    <java.version>17</java.version>
  </properties>

  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>org.springframework.ai</groupId>
        <artifactId>spring-ai-bom</artifactId>
        <version>2.1.0</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
      <dependency>
        <groupId>com.alibaba.cloud.ai</groupId>
        <artifactId>spring-ai-alibaba-extensions-bom</artifactId>
        <version>2.1.0.1</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
      <dependency>
        <groupId>com.alibaba.cloud.ai</groupId>
        <artifactId>spring-ai-alibaba-bom</artifactId>
        <version>2.1.0.1</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
    </dependencies>
  </dependencyManagement>

  <dependencies>
    <dependency>
      <groupId>com.alibaba.cloud.ai</groupId>
      <artifactId>spring-ai-alibaba-agent-framework</artifactId>
    </dependency>
    <dependency>
      <groupId>com.alibaba.cloud.ai</groupId>
      <artifactId>spring-ai-alibaba-dashscope</artifactId>
    </dependency>
  </dependencies>
</project>
```

## 3. 添加模型和工具

创建 `src/main/java/example/QuickStart.java`。工具用固定数据模拟本地库存，便于核对结果。

```java title="src/main/java/example/QuickStart.java"
package example;

import java.util.Objects;
import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import org.springframework.ai.tool.function.FunctionToolCallback;

public class QuickStart {

    public record StockQuery(String sku) {
    }

    public static void main(String[] args) throws Exception {
        var api = DashScopeApi.builder()
                .apiKey(Objects.requireNonNull(
                        System.getenv("AI_DASHSCOPE_API_KEY"), "Set AI_DASHSCOPE_API_KEY"))
                .build();
        var chatModel = DashScopeChatModel.builder()
                .dashScopeApi(api)
                .defaultOptions(DashScopeChatOptions.builder().model("qwen-plus").build())
                .build();

        var stockTool = FunctionToolCallback.builder("lookup_stock", QuickStart::lookupStock)
                .description("Look up the available inventory by SKU")
                .inputType(StockQuery.class)
                .build();

        var agent = ReactAgent.builder()
                .name("inventory_agent")
                .model(chatModel)
                .systemPrompt("Use lookup_stock for inventory questions. Do not guess the quantity.")
                .tools(stockTool)
                .build();

        var answer = agent.call("请用工具查询 SKU-42 的可用库存，并用中文回答。");
        System.out.println(answer.getText());
    }

    private static String lookupStock(StockQuery query) {
        System.out.println("lookup_stock " + query.sku());
        return "SKU-42".equals(query.sku()) ? "12 units available" : "Unknown SKU";
    }
}
```

Agent 将工具定义提供给模型。模型提出 `lookup_stock` 调用后，Agent 执行对应的 Java 方法，并将返回值交给模型生成最终答复。

## 4. 运行并验收

在 `pom.xml` 所在目录执行。用自己的 Key 替换占位值。

```bash
export AI_DASHSCOPE_API_KEY='your-api-key'
mvn -q compile org.codehaus.mojo:exec-maven-plugin:3.6.3:java \
  -Dexec.mainClass=example.QuickStart
```

工具执行时会打印 `lookup_stock SKU-42`，随后回答应包含库存数量 `12`，例如「SKU-42 目前有 12 件可用库存」。

如果报错找不到 Key，确认运行 Maven 的终端已经设置 `AI_DASHSCOPE_API_KEY`。如果百炼拒绝请求，核对工作空间的 Key 和模型权限。需要先在本地试用流程编排时，可以运行 [Graph Core 快速开始](/docs/frameworks/graph-core/quick-start)。

## 下一步

- 想续聊、获取完整状态或接入流式 UI。 [Agents 教程](/docs/frameworks/agent-framework/tutorials/agents)
- 想限制工具调用或审批高风险操作。 [工具与人工审批](/docs/frameworks/agent-framework/advanced/human-in-the-loop)
- 想让流程在进程重启后继续。 [检查点与恢复](/docs/frameworks/graph-core/core/persistence)
- 想从文档找证据再回答。 [RAG 教程](/docs/frameworks/agent-framework/advanced/rag)
