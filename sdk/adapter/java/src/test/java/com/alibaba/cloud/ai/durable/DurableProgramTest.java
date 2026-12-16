package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.JSON;
import static com.alibaba.cloud.ai.durable.Wire.object;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class DurableProgramTest {
    @Test
    void everyBoundaryResumesFromSharedHistory() throws Exception {
        var work = (ObjectNode) JSON.readTree(Path.of("../../../conformance/runtime/program.json").toFile());
        var agent = DurableProgram.define("inspect", "v1", "typed", "1", ctx -> {
            ctx.state().put("visits", ctx.state().path("visits").asInt() + 1);
            ctx.publish(object().put("op", "add").put("path", "/step").put("value", "lookup"));
            var lookup = ctx.activity("query", "lookup", object().put("item", ctx.input()));
            ctx.sleep("delay", 1500);
            String task = ctx.controls().at("/0/input").asText();
            var answer = ctx.await("approval", "go", 2000L);
            var child = ctx.delegate("child", "helper", task, object());
            return ctx.infer("summarize", object().put("n", lookup.result().asLong())
                    .put("child", child.result().asText()).put("answer", answer.path("value").asText()))
                    .decision().path("text").asText();
        });
        var frames = work.withArray("/program/frames");
        var complete = agent.step(work, s -> {});
        assertEquals("complete", complete.path("kind").asText());
        assertEquals("done", complete.path("text").asText());
        assertEquals(1, complete.at("/appState/visits").asInt());
        assertEquals(false, complete.has("stateChange"));
        var changedPatch = work.deepCopy();
        changedPatch.withObject("/program/frames/0/patch/0").put("value", "other");
        assertEquals("program_changed", agent.step(changedPatch, s -> {}).path("reason").asText());
        var changed = work.deepCopy();
        changed.withObject("/program/frames/0/command/calls/0/args").put("item", "changed");
        assertEquals("program_changed", agent.step(changed, s -> {}).path("reason").asText());
        while (!frames.isEmpty()) {
            var expected = frames.remove(frames.size() - 1);
            work.set("controls", expected.required("controls"));
            var step = agent.step(work, s -> {});
            assertEquals(expected.path("patch"), step.at("/stateChange/patch"));
            assertEquals(frames.size(), step.at("/programStep/index").asInt());
            assertEquals(expected.path("label"), step.at("/programStep/label"));
            assertEquals(expected.path("controls").size(), step.path("consumed").size());
            if ("prepare".equals(step.path("kind").asText())) assertEquals(true, step.path("continueAfterModel").asBoolean());
            for (var field : expected.required("command").properties())
                assertEquals(field.getValue().toString(), step.required(field.getKey()).toString());
        }
    }
}
