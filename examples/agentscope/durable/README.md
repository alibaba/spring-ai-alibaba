# 订单 Graph 和可恢复的退款流程

[OrderGraph](src/main/java/com/alibaba/cloud/ai/examples/durable/OrderGraph.java) 用 Durable 节点调用退款流程。[RefundExample](src/main/java/com/alibaba/cloud/ai/examples/durable/RefundExample.java) 用公开的 `HarnessAdapter` 模拟银行回执，收到信号后恢复订单。示例使用文件 checkpoint 和 SQLite，不需要模型密钥。

## 使用公开的 AgentScope 2.1.0-beta2

在 SAA 根目录安装本地 starter 后运行示例。嵌入和 HTTP 两种模式均使用打包后的 JAR。HTTP 测试启动本机回环服务，先后由两个没有 AgentScope JAR 的 Graph 进程提交和恢复订单。预期业务结果为 `paid order-42`。也可以从 IDE 直接运行 `RefundExample.main`。

```bash
./mvnw -pl :spring-ai-alibaba-starter-durable -am install -DskipTests
./mvnw -f examples/agentscope/durable/pom.xml clean test
```

嵌入 beta2 的进程必须使用 networknt 2.0.0。需要 Spring AI 的结构化输出校验器时，将 Graph 客户端与 beta2 Runtime 分开部署，详见[运行方式](../../../spring-boot-starters/spring-ai-alibaba-starter-durable/README.md)。

## 可选的双向适配器验证

`saa-adapter` 配置额外验证由 Durable 运行内层 SAA Graph、审批恢复，以及同一进程中的 Spring AI 和 AgentScope 校验器。这需要配套的 AgentScope Java 开发版源码，包含尚未发布的 `agentscope-durable-adapter-harness-saa` 和兼容 networknt 3 的 Runtime。先在各仓库根目录按顺序安装依赖。

```bash
# AgentScope Java
mvn -T1C -pl :agentscope-extensions-durable-jdbc,:agentscope-core -am install -DskipTests
# Spring AI Alibaba
mvn -pl :spring-ai-alibaba-starter-durable -am install -DskipTests
# AgentScope Java
mvn -T1C -pl :agentscope-durable-adapter-harness-saa -am install -DskipTests
```

在当前示例目录执行 `mvn -Psaa-adapter clean test`。这组测试使用的 AgentScope 开发包不参与 SAA 主工程或本示例的默认构建。

示例通过手动推进来展示每个恢复点。实际宿主调用 `runtime.start()`，用业务订单索引定期补查待唤醒的父图。HTTP 示例的无鉴权路由只绑定本机测试端口，生产服务必须校验租户、任务访问权限和回调来源。
