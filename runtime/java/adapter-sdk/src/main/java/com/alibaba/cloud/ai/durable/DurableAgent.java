package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.JSON;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.function.Consumer;

/** A set of state transitions for one Agent version and one checkpoint codec. */
public record DurableAgent<S>(
        String id,
        String version,
        String harness,
        String stateVersion,
        Class<S> stateType,
        Map<String, Handler<S>> handlers) implements HarnessAdapter {

    public DurableAgent {
        handlers = Map.copyOf(handlers);
        if (!handlers.containsKey("ready")) throw new IllegalArgumentException("Missing ready handler");
    }

    @FunctionalInterface
    public interface Handler<S> {
        ObjectNode step(DurableContext<S> context) throws Exception;
    }

    @Override
    public ObjectNode step(ObjectNode work, Consumer<String> preview) throws Exception {
        var d = work.required("definition");
        if (!id.equals(d.path("id").asText()) || !version.equals(d.path("version").asText())
                || !harness.equals(d.path("harness").asText())
                || !stateVersion.equals(d.path("stateVersion").asText()))
            throw new IllegalArgumentException("Agent definition mismatch");
        var handler = handlers.get(work.required("phase").asText());
        if (handler == null) throw new IllegalArgumentException("Missing step handler");
        var saved = work.required("checkpoint");
        // System deliveries are separate from a user's typed state schema.
        if (!stateType.isAssignableFrom(ObjectNode.class) && saved instanceof ObjectNode checkpoint) {
            var fields = checkpoint.deepCopy();
            fields.remove("signal");
            fields.remove("modelResult");
            saved = fields;
        }
        var state = JSON.treeToValue(saved, stateType);
        return handler.step(new DurableContext<>(work, preview, state));
    }
}
