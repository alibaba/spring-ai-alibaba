package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.*;

/** Exercises the real Java client against the same session as the TypeScript driver. */
public final class SessionTrace {
    public static void main(String[] args) throws Exception {
        var client = new AgentClient(args[0], () -> System.getenv("SAA_TEST_TOKEN"));
        var session = client.open(args[1]);
        var trace = object();
        var receipt = session.message("start", "main", null, "initial");
        trace.set("receipt", receipt);
        var turn = receipt.required("turnId").asText();
        if ("join".equals(args[2])) {
            trace.set("control", session.control(turn, "steer",
                    object().put("input", "additional").put("requestId", "update")));
        } else {
            trace.set("turn", session.turn(turn));
        }
        var page = session.consume("results", null, 100);
        trace.set("page", page);
        trace.set("ack", session.ack("results", null, page, false));
        trace.set("history", session.history(null, null, 100));
        System.out.println(JSON.writeValueAsString(trace));
    }
}
