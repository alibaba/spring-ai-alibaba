package com.alibaba.agentrt;

import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class WorkerMain {
    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        boolean proxy = "true".equals(env.get("AGENTRT_MODEL_PROXY"));
        var model =
                OpenAiChatModel.builder()
                        .options(
                                OpenAiChatOptions.builder()
                                        .baseUrl(
                                                proxy
                                                        ? env.getOrDefault(
                                                                        "AGENTRT_URL",
                                                                        "http://127.0.0.1:8100")
                                                                + "/v1"
                                                        : env.getOrDefault(
                                                                "OPENAI_BASE_URL",
                                                                "http://127.0.0.1:9401/v1"))
                                        .apiKey(
                                                proxy
                                                        ? env.get("AGENTRT_TOKEN")
                                                        : env.getOrDefault(
                                                                "OPENAI_API_KEY", "local"))
                                        .maxRetries(0)
                                        .model(env.getOrDefault("AGENTRT_MODEL", "fixture"))
                                        .build())
                        .build();
        var client =
                new AgentClient(
                        env.getOrDefault("AGENTRT_URL", "http://127.0.0.1:8100"),
                        () -> env.get("AGENTRT_TOKEN"));
        ToolCallback echo =
                new ToolCallback() {
                    public ToolDefinition getToolDefinition() {
                        return ToolDefinition.builder()
                                .name("echo")
                                .description("Echo JSON")
                                .inputSchema("{}")
                                .build();
                    }

                    public String call(String input) {
                        return input;
                    }
                };
        var adapter =
                new SpringAiAdapter(
                        model,
                        Map.of("echo", echo),
                        Boolean.parseBoolean(env.getOrDefault("AGENTRT_STREAM", "false")),
                        (options, work) -> {
                            var bound = (OpenAiChatOptions.Builder) options;
                            var params = work.path("definition").path("modelOptions");
                            if (params.has("temperature"))
                                bound.temperature(params.get("temperature").asDouble());
                            if (params.has("topP")) bound.topP(params.get("topP").asDouble());
                            if (params.has("maxTokens"))
                                bound.maxTokens(params.get("maxTokens").asInt());
                            if (params.has("parallelToolCalls"))
                                bound.parallelToolCalls(
                                        params.get("parallelToolCalls").asBoolean());
                            if (params.has("toolChoice"))
                                bound.toolChoice(params.get("toolChoice").asText());
                            if (params.has("reasoning"))
                                bound.reasoningEffort(params.get("reasoning").asText());
                            if (!proxy) return;
                            var lease = new HashMap<String, Object>();
                            for (String key :
                                    List.of(
                                            "sessionId",
                                            "threadId",
                                            "turnId",
                                            "runId",
                                            "epoch",
                                            "revision")) {
                                var value = work.required(key);
                                lease.put(key, value.isNumber() ? value.asLong() : value.asText());
                            }
                            bound.extraBody(Map.of("agentrtLease", lease));
                        });
        try (var worker = new WorkerHost(client, adapter)) {
            Runtime.getRuntime().addShutdownHook(new Thread(worker::close));
            worker.run("spring-ai", "1");
        }
    }
}
