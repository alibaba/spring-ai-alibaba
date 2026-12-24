package com.alibaba.agentrt;

import static com.alibaba.agentrt.Wire.object;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.publisher.Mono;

/**
 * Run HarnessAgent up to the native model boundary. Capture the prepared context before
 * dispatch. A replacement Worker uses the frozen messages without rerunning prompt hooks.
 * Only Runtime bindings may issue effects. Native workspace tools stay disabled.
 */
public final class HarnessAgentAdapter implements HarnessAdapter {
    private final Model provider;
    private final AgentScopeAdapter codec;
    private final Path workspace;
    private final List<MiddlewareBase> middleware;

    public HarnessAgentAdapter(Model provider, Path workspace, List<MiddlewareBase> middleware) {
        this(provider, workspace, middleware, null);
    }

    public HarnessAgentAdapter(Model provider, Path workspace, List<MiddlewareBase> middleware, Toolkit toolkit) {
        this.provider = provider;
        this.codec = new AgentScopeAdapter(provider, toolkit, workspace);
        this.workspace = workspace;
        this.middleware = List.copyOf(middleware);
    }

    @Override
    public ObjectNode step(ObjectNode work, Consumer<String> preview) throws Exception {
        var command = codec.step(work, preview);
        if (!"ready".equals(work.path("phase").asText())) return command;
        var history = AgentScopeAdapter.restore(command.at("/checkpoint/messages")).stream()
                .filter(m -> m.getRole() != MsgRole.SYSTEM).toList();
        // Only the explicit JSON export survives a Worker replacement. Native agent fields,
        // secrets and filesystem handles are never serialized into a Turn.
        var state = work.withObject("/appState").deepCopy();
        var ctx = AgentScopeAdapter.context(work, state);
        ctx.put("workspace", workspace);
        command.set("appState", state);
        var boundary = Sinks.<String>one();
        Model gate = new Model() {
            public String getModelName() { return provider.getModelName(); }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                boundary.tryEmitValue(JsonUtils.getJsonCodec().toJson(messages));
                return Flux.never();
            }
        };
        var builder = HarnessAgent.builder().name("durable").agentId("durable")
                .model(gate).workspace(workspace)
                .stateStore(new InMemoryAgentStateStore())
                // This pass only prepares model input. Runtime owns the journal
                // and fences late commits, including during overlapping runs.
                .journalEnabled(false)
                .disableSessionPersistence().disableTranscript()
                .disableShellTool().disableFilesystemTools().disableWebTools()
                .disableSubagents().disableDynamicSubagents().disableDynamicSkills()
                .disableDefaultWorkspaceSkills().disableMemoryHooks().disableMemoryTools()
                .disableToolsConfig().disableWorkspaceContext().disableAtPathExpansion()
                .disableCompaction();
        var instructions = work.at("/definition/instructions").asText("");
        if (!instructions.isBlank()) builder.sysPrompt(instructions);
        middleware.forEach(builder::middleware);
        try (var agent = builder.build()) {
            var terminated = agent.streamEvents(history,ctx)
                    .then(Mono.<String>error(new IllegalStateException("Harness ended before inference")));
            var messages = Mono.firstWithSignal(boundary.asMono(),terminated)
                    .block(Duration.ofSeconds(30));
            if (messages == null) throw new IllegalStateException("No native model boundary");
            command.putObject("modelInput").put("nativeMessages", messages);
            return command;
        }
    }
}
