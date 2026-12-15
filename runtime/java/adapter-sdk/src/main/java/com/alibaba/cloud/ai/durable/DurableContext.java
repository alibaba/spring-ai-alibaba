package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.JSON;
import static com.alibaba.cloud.ai.durable.Wire.object;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Consumer;

/** One transition from a versioned checkpoint. External effects go through tool bindings. */
public final class DurableContext<S> {
    public record Tool(String callId, String name, ObjectNode args) {}
    public record Usage(long input, long output) {}

    private final ObjectNode work;
    private final Consumer<String> preview;
    private final ObjectNode businessState;
    private S state;
    private ObjectNode stateChange;

    DurableContext(ObjectNode work, Consumer<String> preview, S state) {
        this.work = work;
        this.preview = preview;
        this.state = state;
        this.businessState = work.withObject("/appState").deepCopy();
    }

    public S state() { return state; }
    public void state(S next) { state = next; }
    public ObjectNode businessState() { return businessState; }
    public JsonNode work() { return work; }
    public OperationRef operation() {
        return JSON.convertValue(work.get("operation"), OperationRef.class);
    }
    public JsonNode outcomes() { return work.path("outcomes"); }
    public JsonNode signal() { return work.at("/checkpoint/signal"); }
    public JsonNode modelResult() { return work.at("/checkpoint/modelResult"); }
    public void preview(String text) { preview.accept(text); }

    public void publish(ObjectNode... patch) {
        if (stateChange == null)
            stateChange = object().put("baseVersion", work.required("observable").required("version").asLong());
        for (var item : patch) stateChange.withArray("patch").add(item);
    }

    private ObjectNode save(String kind) {
        var cmd = object().put("kind", kind);
        cmd.set("checkpoint", JSON.valueToTree(state));
        cmd.set("appState", businessState);
        if (stateChange != null) cmd.set("stateChange", stateChange);
        var consumed = cmd.putArray("consumed");
        for (var control : work.path("controls")) consumed.add(control.required("requestId"));
        return cmd;
    }

    public ObjectNode tools(Tool... calls) {
        return save("dispatch").set("calls", JSON.valueToTree(calls));
    }

    public ObjectNode await(String key, Long wakeAt) {
        var cmd = save("wait").put("key", key);
        if (wakeAt != null) cmd.put("wakeAt", wakeAt);
        return cmd;
    }

    public ObjectNode infer(ObjectNode input) {
        return save("prepare").put("continueAfterModel", true).set("modelInput", input);
    }

    public ObjectNode respond(String text, List<Tool> calls, Usage usage) {
        var cmd = save("decision");
        cmd.putObject("decision").put("text", text).set("calls", JSON.valueToTree(calls));
        if (usage != null) cmd.set("usage", JSON.valueToTree(usage));
        return cmd;
    }

    public ObjectNode apply() {
        var cmd = save("apply");
        var ids = cmd.putArray("resultIds");
        for (var outcome : outcomes()) ids.add(outcome.required("resultId"));
        return cmd;
    }

    public ObjectNode complete(String text) {
        return save("complete").put("text", text);
    }
}
