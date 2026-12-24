package com.alibaba.agentrt;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.nio.file.Path;
import java.util.List;

/** Runs the native model and message adapter. The platform never supplies API credentials. */
public final class AgentScopeWorker {
    private AgentScopeWorker() {}

    public static void main(String[] args) throws Exception {
        var client = new AgentClient(required("AGENTRT_URL"), () -> required("AGENTRT_TOKEN"));
        var name = required("AGENTRT_MODEL");
        var model =
                OpenAIChatModel.builder()
                        .modelName(name)
                        .apiKey(required("OPENAI_API_KEY"))
                        .baseUrl(required("OPENAI_BASE_URL"))
                        .stream(false)
                        .build();
        var harness = System.getenv().getOrDefault("AGENTRT_HARNESS", "agentscope");
        HarnessAdapter adapter = switch (harness) {
            case "agentscope" -> new AgentScopeAdapter(model);
            case "agentscope-harness" -> new HarnessAgentAdapter(
                    model, Path.of(required("AGENTRT_WORKSPACE")), List.of());
            default -> throw new IllegalArgumentException("Unsupported Harness");
        };
        try (var host =
                new WorkerHost(
                        client,
                        (work, preview) -> {
                            if (!name.equals(work.at("/definition/model").asText(name)))
                                throw new IllegalArgumentException("Worker model mismatch");
                            return adapter.step(work, preview);
                        })) {
            Runtime.getRuntime().addShutdownHook(new Thread(host::close));
            host.run(harness, "1");
        }
    }

    private static String required(String key) {
        var value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(key + " required");
        return value;
    }
}
