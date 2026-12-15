package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.JSON;
import static com.alibaba.cloud.ai.durable.Wire.object;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Direct-style Agent handler. Only deterministic code belongs in the body.
 * The body is re-entered after every operation. Use named operations for I/O,
 * and keep external effects out of catch/finally blocks and state decoders.
 */
public final class DurableProgram {
    private DurableProgram() {}

    @FunctionalInterface
    public interface Body {
        String run(Context context) throws Exception;
    }

    public record Call(String name, ObjectNode args) {}

    public record Outcome(
            String callId, String name, String executionId, String resultId,
            JsonNode result, boolean failed) {}

    /** Model decisions include any tools automatically dispatched by the Runtime. */
    public record Inference(JsonNode decision, List<Outcome> outcomes) {}

    public static DurableAgent<ObjectNode> define(
            String id, String version, String harness, String stateVersion, Body body) {
        return define(id, version, harness, stateVersion, body, null, null);
    }

    /** Use the installed Harness for model and local tool attempts only. */
    public static DurableAgent<ObjectNode> define(
            String id, String version, String harness, String stateVersion, Body body,
            HarnessAdapter adapter) {
        DurableAgent.Handler<ObjectNode> attempt =
                step -> adapter.step((ObjectNode) step.work(), step::preview);
        return define(id, version, harness, stateVersion, body, attempt, attempt);
    }

    public static DurableAgent<ObjectNode> define(
            String id, String version, String harness, String stateVersion, Body body,
            DurableAgent.Handler<ObjectNode> model,
            DurableAgent.Handler<ObjectNode> localTools) {
        Objects.requireNonNull(body);
        var handlers = new HashMap<String, DurableAgent.Handler<ObjectNode>>();
        handlers.put("ready", step -> new Context(step.work()).advance(body));
        handlers.put("apply", DurableContext::apply);
        if (model != null) handlers.put("model", model);
        if (localTools != null) handlers.put("tools", localTools);
        return new DurableAgent<>(id, version, harness, stateVersion, ObjectNode.class, handlers);
    }

    private static final class Boundary extends RuntimeException {
        private Boundary() { super(null, null, false, false); }
    }

    public static final class Context {
        private final JsonNode work;
        private final JsonNode frames;
        private final ObjectNode state;
        private int index;
        private ObjectNode pending;
        private final ArrayNode changes = JSON.createArrayNode();

        private Context(JsonNode work) {
            this.work = work;
            var program = work.path("program");
            frames = program.path("frames");
            state = (ObjectNode) (program.isObject()
                    ? program.required("initialState") : work.required("appState")).deepCopy();
        }

        public String input() { return work.required("input").asText(); }
        public String subject() { return work.required("subject").asText(); }
        public String handler() { return work.path("handler").asText(null); }
        public JsonNode business() { return work.path("business").deepCopy(); }
        public ObjectNode state() { return state; }
        public void publish(ObjectNode... patch) {
            for (var change : patch) changes.add(change.deepCopy());
        }

        public JsonNode controls() {
            return (index < frames.size() ? frames.get(index) : work).path("controls").deepCopy();
        }

        private ObjectNode advance(Body body) throws Exception {
            for (var tool : work.at("/definition/tools"))
                if (tool.path("returnDirect").asBoolean())
                    throw new IllegalArgumentException("Program must handle all tool results");
            try {
                var answer = body.run(this);
                if (pending == null) {
                    if (index != frames.size()) return changed();
                    return next(object().put("kind", "complete").put("text", answer), null);
                }
            } catch (Boundary boundary) {
                if (pending == null) throw boundary;
            }
            return pending;
        }

        private ObjectNode next(ObjectNode command, String label) {
            command.putObject("checkpoint");
            command.set("appState", state.deepCopy());
            if (!changes.isEmpty())
                command.putObject("stateChange")
                        .put("baseVersion", work.required("observable").required("version").asLong())
                        .set("patch", changes.deepCopy());
            var consumed = command.putArray("consumed");
            for (var control : work.path("controls")) consumed.add(control.required("requestId"));
            var position = command.putObject("programStep").put("index", index);
            if (label != null) position.put("label", label);
            if ("prepare".equals(command.path("kind").asText())) command.put("continueAfterModel", true);
            return command;
        }

        private static ObjectNode changed() {
            return object().put("kind", "suspend").put("reason", "program_changed");
        }

        private static boolean sameValue(JsonNode expected, JsonNode actual) {
            return expected.equals((left, right) ->
                    left.isNumber() && right.isNumber()
                            ? left.decimalValue().compareTo(right.decimalValue())
                            : left.equals(right) ? 0 : 1, actual);
        }

        private JsonNode step(String label, ObjectNode command) {
            if (pending != null) throw new Boundary();
            if (!label.matches("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}"))
                throw new IllegalArgumentException("Invalid program label");
            if (index < frames.size()) {
                var frame = frames.get(index);
                // Wire numbers have value semantics regardless of the originating SDK.
                if (label.equals(frame.required("label").asText())
                        && sameValue(command, frame.required("command"))
                        && (frame.has("patch") ? sameValue(changes, frame.get("patch")) : changes.isEmpty())) {
                    changes.removeAll();
                    index++;
                    return frame.required("result").deepCopy();
                }
                pending = changed();
            } else {
                for (var frame : frames) {
                    if (label.equals(frame.required("label").asText())) {
                        pending = changed();
                        throw new Boundary();
                    }
                }
                pending = next(command.deepCopy(), label);
            }
            throw new Boundary();
        }

        private void requireBinding(String name, Predicate<JsonNode> enabled) {
            for (var binding : work.at("/definition/tools"))
                if (name.equals(binding.path("name").asText()) && enabled.test(binding)) return;
            throw new IllegalArgumentException("Unregistered operation");
        }

        private static List<Outcome> outcomes(JsonNode result) {
            return List.of(JSON.convertValue(result.required("outcomes"), Outcome[].class));
        }

        public List<Outcome> parallel(String label, Call... calls) {
            if (calls.length == 0 || calls.length > 64) throw new IllegalArgumentException("Invalid tool batch");
            var command = object().put("kind", "dispatch");
            var batch = command.putArray("calls");
            for (int i = 0; i < calls.length; i++) {
                var call = calls[i];
                requireBinding(call.name(), binding -> true);
                batch.addObject().put("callId", "program." + index + "." + i)
                        .put("name", call.name()).set("args", Objects.requireNonNull(call.args()));
            }
            return outcomes(step(label, command));
        }

        public Outcome tool(String label, String name, ObjectNode args) {
            return parallel(label, new Call(name, args)).get(0);
        }

        public Outcome activity(String label, String name, ObjectNode args) {
            requireBinding(name, binding -> binding.path("activity").asBoolean());
            return tool(label, name, args);
        }

        public Outcome delegate(String label, String name, String task, ObjectNode options) {
            requireBinding(name, binding -> "delegate".equals(binding.path("route").asText()));
            return tool(label, name, options.deepCopy().put("task", task));
        }

        public Inference generate(String label, String prompt) {
            if (prompt.isBlank()) throw new IllegalArgumentException("Missing prompt");
            return infer(label, object().put("programPrompt", prompt));
        }

        public Inference infer(String label, ObjectNode input) {
            var command = object().put("kind", "prepare");
            command.set("modelInput", input);
            var result = step(label, command);
            return new Inference(result.required("decision"), outcomes(result));
        }

        public JsonNode await(String label, String signal, Long delayMs) {
            var command = object().put("kind", "wait").put("key", signal);
            if (delayMs != null) command.put("delayMs", delay(delayMs));
            return step(label, command);
        }

        public void sleep(String label, long delayMs) {
            step(label, object().put("kind", "wait").put("key", label)
                    .put("delayMs", delay(delayMs)).put("timerOnly", true));
        }

        private long delay(long value) {
            if (value < 0) throw new IllegalArgumentException("Negative delay");
            return value;
        }
    }
}
