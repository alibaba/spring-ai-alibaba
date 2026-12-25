# Spring AI Alibaba Sandbox

This module exposes sandbox capabilities as Spring AI `ToolCallback` instances. A regular
Spring AI Alibaba `ReactAgent` can therefore run Python, shell, filesystem, and browser
operations in an isolated environment instead of on the application host.

The module ships with an adapter for AgentScope Runtime 1.0.2 (Docker-backed sandboxes),
but tool callbacks only depend on a small backend-neutral SPI in
`com.alibaba.cloud.ai.sandbox.spi`, so other sandbox control planes can be plugged in
without changing agent code.

## Requirements

- Java 17 or later
- A running Docker daemon accessible to the application process (for the bundled runtime backend)
- A supported chat model

Add the sandbox and Agent Framework dependencies:

```xml
<dependency>
    <groupId>com.alibaba.cloud.ai</groupId>
    <artifactId>spring-ai-alibaba-agent-framework</artifactId>
</dependency>
<dependency>
    <groupId>com.alibaba.cloud.ai</groupId>
    <artifactId>spring-ai-alibaba-sandbox</artifactId>
</dependency>
```

Manage their versions with the Spring AI Alibaba BOM used by the rest of the
application.

## Use Python and shell tools with ReactAgent

Create one backend for the application, open a session per user/session isolation
boundary, and clean up its containers during application shutdown:

```java
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.sandbox.ToolkitInit;
import com.alibaba.cloud.ai.sandbox.runtime.RuntimeSandboxBackend;
import com.alibaba.cloud.ai.sandbox.spi.SandboxSession;
import com.alibaba.cloud.ai.sandbox.spi.SandboxType;
import org.springframework.ai.chat.model.ChatModel;

import java.util.List;

RuntimeSandboxBackend sandboxBackend = new RuntimeSandboxBackend();

SandboxSession sandbox = sandboxBackend.open("user-123", "session-456", SandboxType.BASE);

// Configure or inject the ChatModel used by the application.
ReactAgent agent = ReactAgent.builder()
        .name("sandbox_agent")
        .description("An agent that executes code in an isolated sandbox.")
        .instruction("Use the Python or shell tool when code execution is required.")
        .model(chatModel)
        .tools(List.of(
                ToolkitInit.RunPythonCodeTool(sandbox),
                ToolkitInit.RunShellCommandTool(sandbox)))
        .build();

try {
    agent.invoke("Use Python to calculate the first 20 Fibonacci numbers.");
}
finally {
    sandboxBackend.cleanup();
}
```

In a Spring Boot application, prefer declaring the backend as a singleton bean with
explicit lifecycle methods:

```java
@Bean(initMethod = "start", destroyMethod = "cleanup")
RuntimeSandboxBackend sandboxBackend() {
    return new RuntimeSandboxBackend(new SandboxService(ManagerConfig.builder().build()), true);
}
```

Wrapping an existing service leaves the backend in the `NEW` state, so `start()` must run
before `open()`. `cleanup()` is idempotent and closes the backend; calling `start()` or
`open()` afterwards fails fast, so create a new backend to restart.

Create a separate session per user/session isolation boundary. Do not reuse the same user
and session identifiers for mutually untrusted workloads.

## Other tool groups

`ToolkitInit` also provides callbacks for:

- `SandboxType.FILESYSTEM`: reading, writing, editing, moving, and searching files
- `SandboxType.BROWSER`: navigation, interaction, screenshots, and page inspection
- `SandboxType.BASE`: Python and shell execution, plus MCP tool hosting

MCP tools are created through `ToolkitInit.getMcpTools(session, serverConfigs, whitelist, blacklist)`.
Only expose the minimum tool set required by the agent.

## Sandbox SPI

Tool callbacks talk to `com.alibaba.cloud.ai.sandbox.spi.SandboxSession`:

- `SandboxBackend.open(userId, sessionId, type)` opens an isolated session;
- `SandboxSession.callTool(name, arguments)` invokes a sandbox tool by wire name;
- `SandboxSession.addMcpServers(...)` and `listTools(...)` support MCP tools;
- `SandboxToolDefinitions` carries the model-visible name, wire name, description, and
  JSON Schema for all 36 built-in tools.

The bundled adapter is `com.alibaba.cloud.ai.sandbox.runtime.RuntimeSandboxBackend`. To
target another sandbox control plane (for example a remote Kubernetes service or
AgentScope 2.x harness sandboxes), implement `SandboxBackend` and `SandboxSession`; no
tool callback or `ToolkitInit` factory needs to change.

## Version note: AgentScope Runtime 1.0.2

The bundled adapter depends on `io.agentscope:agentscope-runtime-sandbox-core:1.0.2`.
That is not an oversight: on Maven Central the `agentscope-runtime-*` artifact line only
publishes 1.0.2 (January 2026), and `agentscope-runtime-java` has had no newer release.
AgentScope Java 2.x moved sandbox support to `io.agentscope.harness.agent.sandbox` and
`agentscope-extensions-sandbox` (2.x, Kubernetes/AgentRun/Daytona/E2B backends), which is a
different API rather than a drop-in upgrade. The SPI in this module is the migration point
for switching to that API or to a remote control plane.

## Deployment boundary

The bundled implementation uses AgentScope Runtime's Docker-backed `SandboxService`. The
application process must be able to reach the Docker daemon and create the required
sandbox containers.

This module is not a generic client for an arbitrary remote Kubernetes sandbox service by
default; integrate one by implementing the SPI (`SandboxBackend` / `SandboxSession`).

For production deployments, also apply container resource limits, network policies, image
allowlists, read-only mounts, and cleanup monitoring appropriate to the trust level of
executed code.
