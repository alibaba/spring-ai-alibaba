# AgentScope Multi-Agent Example

This module implements the **multiple agent subgraphs handoffs** pattern (same logic as [handoffs-multiagent](../../multiagent-patterns/handoffs-multiagent)), with the support agent using **AgentScope** via `AgentScopeAgent`. Distinct sales and support agents exist as separate nodes in a StateGraph. Handoff tools navigate between agent nodes by updating `active_agent`, which the parent graph's conditional edges use for routing.

Graph Engineering examples that use AgentScope Java have been moved to
`../../graphengineering` so the handoff example stays focused on the handoff
pattern. See `examples/graphengineering` for the RepoOps issue workflow where
Spring AI Alibaba owns orchestration and AgentScope Java implements business
nodes.

## Architecture

- **Separate agents as graph nodes**  
  Sales and support agents are separate nodes. Sales uses Spring AI ReactAgent; support uses AgentScope ReActAgent via AgentScopeAgent with Toolkit. The parent StateGraph routes between them based on `active_agent`.

- **Handoff tools**  
  - `TransferToSupportTool`: Sales agent (ReactAgent) uses it to hand off to support. Updates `active_agent`, uses `returnDirect=true` so the agent exits immediately.
  - `TransferToSalesTool`: Support agent (AgentScopeAgent) uses it to hand off to sales. Registered via AgentScope Toolkit; uses `ToolContextHelper.getStateForUpdate()` to update `active_agent`.

- **Conditional routing**  
  - `route_initial`: START → sales_agent or support_agent (default: sales).
  - `route_after_sales`: If `active_agent` is support_agent → support_agent; else → END.
  - `route_after_support`: If `active_agent` is sales_agent → sales_agent; else → END.

## Modifying state in AgentScope tools

AgentScope 2.x tools receive an injected `ToolContext`. Each invocation sees a snapshot of graph state and an independent update map. The node publishes updates after successful completion. Parallel writes to the same key require a reducer. Each demo request uses a fresh thread and the parent graph keeps no checkpoints. See the [starter guide](../../../spring-boot-starters/spring-ai-alibaba-starter-agentscope/README.md) for continuous sessions.

```java
@Tool(name = "transfer_to_sales", description = "...")
public String transferToSales(
        @ToolParam(name = "reason", description = "...") String reason,
        ToolContext toolContext) {
    // Update state: put keys into the map; merged when node completes
    ToolContextHelper.getStateForUpdate(toolContext).ifPresent(update ->
            update.put("active_agent", "sales_agent"));
    return "Transferred to sales agent.";
}
```

**Read state:**
```java
OverAllState state = ToolContextHelper.getState(toolContext).orElse(null);
```

**Update state:**  
Put keys into `getStateForUpdate(toolContext)`; the graph must declare those keys in its key strategies (e.g. `ReplaceStrategy` for `active_agent` or `extraState`).

See `UpdateExtraStateTool` for a full example that reads state and updates `extraState`.

## Design choices

1. **returnDirect on handoff tools (Spring AI)**  
   Sales agent's TransferToSupportTool uses an explicit `ToolDefinition` with `ToolMetadata.builder().returnDirect(true)` so the agent exits immediately after the tool.

2. **State update**  
   Tools use `ToolContextHelper.getStateForUpdate(toolContext)` to set `active_agent` (or other keys). The update is merged into the graph state when the agent node completes.

3. **AgentScope Toolkit**  
   Support agent uses `io.agentscope.core.tool.Toolkit` and `ReActAgent.builder().toolkit(toolkit)`. Tools use `io.agentscope.core.tool.Tool` and `@ToolParam`; `ToolContext` is auto-injected.

## Project layout

```
examples/agentscope/handoffs/
├── pom.xml
├── README.md
└── src/main/
    ├── java/.../agentscope/
    │   ├── AgentScopeApplication.java
    │   ├── AgentScopeHandoffsConfig.java   # StateGraph, agents, routing
    │   ├── AgentScopeHandoffsService.java  # invokes graph
    │   ├── AgentScopeHandoffsRunner.java   # optional demo runner
    │   ├── route/
    │   │   ├── RouteInitialAction.java     # START → sales or support
    │   │   ├── RouteAfterSalesAction.java  # sales → support or END
    │   │   └── RouteAfterSupportAction.java # support → sales or END
    │   ├── state/
    │   │   └── AgentScopeStateConstants.java
    │       └── tools/
    │       ├── TransferToSalesTool.java    # support → sales (AgentScope Toolkit)
    │       ├── TransferToSupportTool.java  # sales → support (Spring AI)
    │       └── UpdateExtraStateTool.java  # example: read state + update extraState
    └── resources/
        └── application.yml
```

## How to run

### Prerequisites

- JDK 17+
- Maven 3.6+
- **DashScope API key**: `export AI_DASHSCOPE_API_KEY=your-key`

### Build

Install the local AgentScope starter, BOM and Studio from the repository root.

```bash
./mvnw -pl :spring-ai-alibaba-starter-agentscope,:spring-ai-alibaba-bom,:spring-ai-alibaba-studio -am -B install -DskipTests
```

The default is AgentScope 2.0.5. Add `-Dagentscope.version=2.1.0-beta2` to the example build to use the beta.

```bash
cd examples/agentscope/handoffs
../../../mvnw -B package -DskipTests
```

### Run the demo on startup

Set `agentscope.runner.enabled=true` (in `application.yml` or env), then start the app:

```bash
export AGENTSCOPE_RUNNER_ENABLED=true
java -jar target/handoffs-0.0.1-SNAPSHOT.jar
```

Or run without the demo (app starts and waits for your own calls):

```bash
AGENTSCOPE_RUNNER_ENABLED=false ../../../mvnw spring-boot:run
```

### Chat UI (recommended)

Start the app, then open the built-in chat UI in your browser:

```bash
../../../mvnw spring-boot:run
# Open http://localhost:8089/chatui/index.html
```

Select the `agent_scope_handoffs` graph in the UI to type messages and see Sales / Support agent responses and handoffs in real time.

### Using in your own code

```java
@Autowired
AgentScopeHandoffsService service;

var result = service.run("Hi, I'm having trouble with my account login. Can you help?");
result.messages().forEach(msg -> System.out.println(msg.getText()));
```

## Configuration

- **`spring.ai.dashscope.api-key`**  
  Required. Defaults to `AI_DASHSCOPE_API_KEY` env var.

- **`agentscope.runner.enabled`**  
  If `true`, runs the AgentScope multi-agent handoffs demo on startup. Default: `true`.

## Related

- [handoffs-multiagent](../../multiagent-patterns/handoffs-multiagent) - Same pattern with both agents as Spring AI ReactAgent
- [AgentScope Java](https://java.agentscope.io/) - AgentScope framework documentation
