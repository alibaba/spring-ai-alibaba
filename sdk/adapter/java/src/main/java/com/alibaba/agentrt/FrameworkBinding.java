package com.alibaba.agentrt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.function.Consumer;

/** Restrict an embedded framework Worker to one published definition and checkpoint codec. */
public record FrameworkBinding(String id, String version, String harness, String stateVersion,
        HarnessAdapter adapter) implements HarnessAdapter {

    public FrameworkBinding {
        if (id.isBlank() || version.isBlank() || harness.isBlank() || stateVersion.isBlank())
            throw new IllegalArgumentException("Agent id, version, harness and stateVersion are required");
    }

    @Override
    public ObjectNode step(ObjectNode work, Consumer<String> preview) throws Exception {
        var def = work.required("definition");
        if (!id.equals(def.path("id").asText()) || !version.equals(def.path("version").asText())
                || !harness.equals(def.path("harness").asText())
                || !stateVersion.equals(def.path("stateVersion").asText()))
            throw new IllegalArgumentException("Unexpected Agent definition for " + id + "/" + version);
        return adapter.step(work, preview);
    }
}
