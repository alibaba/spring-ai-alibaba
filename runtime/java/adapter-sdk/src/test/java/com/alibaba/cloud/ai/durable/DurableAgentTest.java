package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.object;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DurableAgentTest {
    record State(int count) {}

    @Test
    void typedCheckpointCanReceiveSignalsAndModelDecisions() throws Exception {
        var agent = new DurableAgent<>("a", "v1", "test", "1", State.class,
                Map.of("ready", ctx -> ctx.complete(ctx.signal().path("value").asText()
                        + ctx.modelResult().path("text").asText() + ctx.state().count())));
        var work = object().put("phase", "ready");
        work.putObject("definition").put("id", "a").put("version", "v1")
                .put("harness", "test").put("stateVersion", "1");
        var checkpoint = work.putObject("checkpoint").put("count", 2);
        checkpoint.putObject("signal").put("value", "data");
        checkpoint.putObject("modelResult").put("text", "reply");
        var result = agent.step(work, x -> {});
        assertEquals("datareply2", result.path("text").asText());
        assertEquals(object().put("count", 2), result.required("checkpoint"));
    }

    @Test
    void transitionCommandsCarryTheCheckpointAndResultIdentity() throws Exception {
        var agent = new DurableAgent<>("a", "v1", "test", "1", ObjectNode.class, Map.of(
            "ready", c -> c.tools(new DurableContext.Tool("job", "inspect", object())),
            "apply", DurableContext::apply,
            "model", c -> c.respond("ok", List.of(), new DurableContext.Usage(10, 3)),
            "wait", c -> c.await("release", 1234L)));
        try (var host = new WorkerHost(null, agent)) {
            var request = host.claimRequest("test", "1");
            assertEquals("a", request.required("agentId").asText());
            assertEquals("v1", request.required("definitionVersion").asText());
            assertThrows(IllegalArgumentException.class, () -> host.claimRequest("other", "1"));
        }
        var work = object().put("phase", "ready");
        work.putObject("definition").put("id", "a").put("version", "v1").put("harness", "test").put("stateVersion", "1");
        work.putObject("checkpoint").put("position", 3);
        work.putArray("controls").addObject().put("requestId", "msg");
        var dispatch = agent.step(work, x -> {});
        assertEquals("dispatch", dispatch.path("kind").asText());
        assertEquals("job", dispatch.at("/calls/0/callId").asText());
        assertEquals(3, dispatch.at("/checkpoint/position").asInt());
        assertEquals("msg", dispatch.at("/consumed/0").asText());
        work.putArray("outcomes").addObject().put("resultId", "stable");
        assertEquals("stable", agent.step(work.put("phase", "apply"), x -> {}).at("/resultIds/0").asText());
        assertEquals(10, agent.step(work.put("phase", "model"), x -> {}).at("/usage/input").asInt());
        assertEquals(1234L, agent.step(work.put("phase", "wait"), x -> {}).path("wakeAt").asLong());
        work.withObject("/definition").put("version", "v2");
        assertThrows(IllegalArgumentException.class, () -> agent.step(work,x -> {}));
    }
}
