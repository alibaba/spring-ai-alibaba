package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.object;

/** JVM half of the process replacement scenario in tests/e2e/interop.test.mjs. */
public final class ProgramWorker {
    public static void main(String[] args) throws Exception {
        var agent = DurableProgram.define("handoff", "1", "portable", "1", ctx -> {
            ctx.state().put("started", ctx.state().path("started").asInt() + 1);
            ctx.publish(object().put("op", "add").put("path", "/phase").put("value", "requested"));
            var item = ctx.tool("lookup", "lookup", object().put("id", ctx.input()));
            ctx.publish(object().put("op", "replace").put("path", "/phase").put("value", "review"));
            var answer = ctx.await("review", "go", null);
            ctx.publish(object().put("op", "replace").put("path", "/phase").put("value", "done"));
            return item.result().asText() + "/" + answer.path("value").asText()
                    + "/" + ctx.state().path("started").asInt();
        });
        var client = new AgentClient(args[0], () -> System.getenv("SAA_TEST_TOKEN"));
        try (var host = new WorkerHost(client, agent)) {
            host.run("portable", "1");
        }
    }
}
