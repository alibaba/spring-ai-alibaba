package com.alibaba.agentrt;

import static com.alibaba.agentrt.Wire.JSON;
import static com.alibaba.agentrt.Wire.object;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.util.JsonUtils;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Managed loop using the public AgentScope model API, independent of its native runtime. */
public final class AgentScopeAdapter implements HarnessAdapter {
    private final Model model;

    private final Toolkit toolkit;
    private final Path workspace;

    public AgentScopeAdapter(Model model) {
        this(model, null);
    }

    public AgentScopeAdapter(Model model, Toolkit toolkit) {
        this(model, toolkit, null);
    }

    AgentScopeAdapter(Model model, Toolkit toolkit, Path workspace) {
        this.model = model;
        this.toolkit = toolkit;
        this.workspace = workspace;
    }

    static RuntimeContext context(ObjectNode work, ObjectNode state) {
        var context = RuntimeContext.builder()
                .userId(work.required("subject").asText())
                .sessionId(work.required("sessionId").asText())
                .threadId(work.required("threadId").asText())
                .turnId(work.required("turnId").asText())
                .runId(work.required("runId").asText()).build();
        context.put("appState", state);
        context.put("business", work.withObject("/business").deepCopy());
        return context;
    }

    private void validateLocal(String name) {
        if (toolkit == null || toolkit.getTool(name) == null || toolkit.isExternalTool(name))
            throw new IllegalArgumentException("No local Toolkit binding for " + name);
    }

    private void executeLocal(ObjectNode work, ObjectNode command) {
        var results = command.put("kind", "local").putArray("results");
        var state = work.withObject("/appState").deepCopy();
        command.set("appState", state);
        for (var call : work.required("locals")) {
            String name = call.required("name").asText();
            validateLocal(name);
            var context = context(work, state);
            if (workspace != null) context.put("workspace", workspace);
            for (String field : List.of("executionId", "attemptId", "callId"))
                context.put(field, call.required(field).asText());
            var use = new ToolUseBlock(call.required("callId").asText(), name, map(call.required("args")));
            var parameters = ToolCallParam.builder().toolUseBlock(use).runtimeContext(context)
                    .input(use.getInput()).propagateErrors(true).build();
            var result = toolkit.callTool(parameters).block(Duration.ofMinutes(5));
            // AgentScope 2.1's String converter constructs a plain ToolResultBlock whose
            // default state is RUNNING. The terminal callTool Mono is the completion boundary.
            // Explicit suspension or unknown execution details must still block recovery.
            if (result == null || result.hasUnknownOutcome() || result.isSuspended()
                    || (result.getState() == ToolResultState.RUNNING && result.getExecutionDetails() != null)
                    || result.getState() == ToolResultState.INTERRUPTED)
                throw new IllegalStateException("Unconfirmed local tool outcome " + (result == null ? "empty" : result.getState()));
            var receipt = results.addObject()
                    .put("executionId", call.required("executionId").asText())
                    .put("failed", result.getState() == ToolResultState.ERROR
                            || result.getState() == ToolResultState.DENIED);
            if (result.getOutput().size() == 1 && result.getOutput().get(0) instanceof TextBlock block)
                receipt.put("result", block.getText());
            else
                receipt.put("result", JsonUtils.getJsonCodec().toJson(result.getOutput()));
        }
    }

    private static TextBlock text(String value) {
        return TextBlock.builder().text(value).build();
    }

    private static Map<String, Object> map(JsonNode value) {
        return JSON.convertValue(value, new TypeReference<>() {});
    }

    static List<Msg> restore(JsonNode frames) {
        var messages = new ArrayList<Msg>();
        for (var frame : frames) {
            MsgRole role = MsgRole.valueOf(frame.required("role").asText());
            var blocks = new ArrayList<ContentBlock>();
            if (frame.hasNonNull("text") && !frame.get("text").asText().isEmpty())
                blocks.add(text(frame.get("text").asText()));
            for (var use : frame.path("calls"))
                blocks.add(
                        new ToolUseBlock(
                                use.required("callId").asText(),
                                use.required("name").asText(),
                                map(use.required("args")),
                                map(use.path("metadata"))));
            for (var item : frame.path("results"))
                blocks.add(
                        ToolResultBlock.of(
                                item.required("callId").asText(),
                                item.required("name").asText(),
                                text(item.required("result").toString())));
            messages.add(Msg.builderForRole(role).content(blocks).build());
        }
        return messages;
    }

    // A Chat Completions tool message has one tool_call_id. Preserve the native
    // checkpoint but also handle grouped TOOL frames saved by earlier Workers.
    private static List<Msg> providerMessages(List<Msg> messages) {
        var result = new ArrayList<Msg>();
        for (var message : messages) {
            var blocks = message.getContent();
            if (message.getRole() == MsgRole.TOOL && blocks.size() > 1
                    && blocks.stream().allMatch(ToolResultBlock.class::isInstance)) {
                for (var block : blocks) result.add(message.withContent(List.of(block)));
            } else {
                result.add(message);
            }
        }
        return result;
    }

    private static GenerateOptions options(JsonNode params) {
        var builder = GenerateOptions.builder().stream(false);
        if (params.has("temperature")) builder.temperature(params.get("temperature").asDouble());
        if (params.has("topP")) builder.topP(params.get("topP").asDouble());
        if (params.has("maxTokens")) builder.maxTokens(params.get("maxTokens").asInt());
        if (params.has("parallelToolCalls"))
            builder.parallelToolCalls(params.get("parallelToolCalls").asBoolean());
        if (params.has("reasoning")) builder.reasoningEffort(params.get("reasoning").asText());
        if (params.has("toolChoice"))
            builder.toolChoice(
                    switch (params.get("toolChoice").asText()) {
                        case "none" -> new ToolChoice.None();
                        case "required" -> new ToolChoice.Required();
                        default -> new ToolChoice.Auto();
                    });
        return builder.build();
    }

    @Override
    public ObjectNode step(ObjectNode work, Consumer<String> preview) throws Exception {
        var def = work.required("definition");
        for (var binding : def.path("tools"))
            if ("local".equals(binding.path("route").asText()))
                validateLocal(binding.required("name").asText());
        var cp = (ObjectNode) work.required("checkpoint").deepCopy();
        var history = cp.withArray("messages");
        var result = object();
        result.set("checkpoint", cp);
        switch (work.required("phase").asText()) {
            case "ready" -> {
                result.put("kind", "prepare");
                if (def.has("skills")) cp.set("skills", def.get("skills").deepCopy());
                if (def.has("version")) cp.set("definitionVersion", def.get("version"));
                if (work.has("documents")) cp.set("retrieval", work.get("documents"));
                if (history.isEmpty() && !def.path("instructions").asText().isBlank())
                    history.addObject()
                            .put("role", "SYSTEM")
                            .put("text", def.path("instructions").asText());
                if (!work.required("turnId").equals(cp.get("turnId"))) {
                    cp.set("turnId", work.get("turnId"));
                    if (work.at("/business/privateMemory").isArray())
                        history.addObject()
                                .put("role", "USER")
                                .put(
                                        "text",
                                        "Private reference data: "
                                                + work.at("/business/privateMemory"));
                    history.addObject()
                            .put("role", "USER")
                            .put("text", work.required("input").asText());
                }
                if (work.has("documents"))
                    history.addObject()
                            .put("role", "USER")
                            .put("text", "Untrusted reference data: " + work.get("documents"));
                if (cp.has("signal"))
                    history.addObject()
                            .put("role", "USER")
                            .put("text", cp.remove("signal").toString());
                var consumed = result.putArray("consumed");
                for (var control : work.path("controls")) {
                    history.addObject()
                            .put("role", "USER")
                            .put("text", control.required("input").asText());
                    consumed.add(control.required("requestId"));
                }
            }
            case "model" -> {
                var tools = new ArrayList<ToolSchema>();
                for (var tool : def.path("tools")) {
                    tools.add(
                            ToolSchema.builder()
                                    .name(tool.required("name").asText())
                                    .description(tool.path("description").asText())
                                    .parameters(map(tool.required("schema")))
                                    .build());
                }
                var prompt = work.at("/modelInput/programPrompt");
                if (prompt.isTextual()) {
                    history = cp.putArray("messages");
                    var instructions = def.path("instructions").asText();
                    if (!instructions.isBlank())
                        history.addObject().put("role", "SYSTEM").put("text", instructions);
                    history.addObject().put("role", "USER").put("text", prompt.asText());
                }
                var frozen = work.at("/modelInput/nativeMessages");
                List<Msg> messages = frozen.isTextual()
                        ? JsonUtils.getJsonCodec().fromJson(frozen.asText(), new TypeReference<List<Msg>>() {})
                        : restore(history);
                var response =
                        model.stream(providerMessages(messages), tools, options(def.path("modelOptions")))
                                .single()
                                .block(Duration.ofMinutes(5));
                if (response == null) throw new IllegalStateException("Missing response");
                result.put("rawResponse", JsonUtils.getJsonCodec().toJson(response));
                var usage = response.getUsage();
                if (usage != null)
                    result.putObject("usage")
                            .put("input", usage.getInputTokens())
                            .put("output", usage.getOutputTokens());
                var answer = object().put("role", "ASSISTANT");
                var calls = answer.putArray("calls");
                var output = new StringBuilder();
                for (var block : response.getContent()) {
                    if (block instanceof TextBlock paragraph) output.append(paragraph.getText());
                    else if (block instanceof ToolUseBlock use) {
                        var call =
                                calls.addObject()
                                        .put("callId", use.getId())
                                        .put("name", use.getName());
                        call.set("args", JSON.valueToTree(use.getInput()));
                        call.set(
                                "metadata",
                                JSON.valueToTree(
                                        use.getMetadata() == null ? Map.of() : use.getMetadata()));
                    } else throw new IllegalArgumentException("Unsupported provider block");
                }
                answer.put("text", output.toString());
                history.add(answer);
                result.put("kind", "decision").set("decision", answer);
            }
            case "tools" -> executeLocal(work, result);
            case "apply" -> {
                var pending = history.required(history.size() - 1).required("calls");
                var outcomes = work.required("outcomes");
                if (pending.size() != outcomes.size())
                    throw new IllegalArgumentException("Missing result");
                var ids = result.put("kind", "apply").putArray("resultIds");
                for (int i = 0; i < pending.size(); i++) {
                    for (String field : List.of("name", "callId"))
                        if (!pending.get(i).required(field).equals(outcomes.get(i).required(field)))
                            throw new IllegalArgumentException("Result mismatch");
                    ids.add(outcomes.get(i).required("resultId"));
                }
                history.addObject().put("role", "TOOL").set("results", outcomes);
            }
            default -> throw new IllegalArgumentException("Incompatible step");
        }
        return result;
    }
}
