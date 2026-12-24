package com.alibaba.agentrt;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolParam;
import org.junit.jupiter.api.Test;

public class NativeScopeToolTest {
    @Tool(description = "Check a workspace file")
    public String inspect(@ToolParam(name = "file", description = "File name") String file, RuntimeContext context) {
        assertEquals("readme", file);
        assertEquals("e1", context.get("executionId"));
        assertEquals("owner", context.getUserId());
        assertEquals("project", context.<ObjectNode>get("business").path("name").asText());
        context.<ObjectNode>get("appState").put("status", "read");
        return "checked";
    }

    @Test
    void passesBoundContextAndEmitsBusinessStateOnlyWithTheResult() throws Exception {
        var toolkit = new Toolkit();
        toolkit.registerTool(this);
        var work = Wire.object().put("phase", "tools").put("sessionId", "s").put("subject", "owner")
                .put("turnId", "t").put("runId", "r").put("threadId", "main");
        work.putObject("definition").putArray("tools").addObject().put("name", "inspect").put("route", "local");
        work.putObject("checkpoint");
        work.putObject("appState");
        work.putObject("business").put("name", "project");
        work.putArray("locals").addObject().put("name", "inspect").put("executionId", "e1")
                .put("attemptId", "a").put("callId", "c").putObject("args").put("file", "readme");
        var change = new AgentScopeAdapter(null, toolkit).step(work, s -> {});
        assertEquals("read", change.at("/appState/status").asText());
        assertTrue(change.at("/results/0/result").asText().contains("checked"));
        assertEquals("e1", change.at("/results/0/executionId").asText());
        assertTrue(work.path("appState").isEmpty());
    }
}
