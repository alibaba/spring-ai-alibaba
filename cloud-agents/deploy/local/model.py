# Copyright 2024-2026 the original author or authors. Apache-2.0.
"""Deterministic OpenAI-compatible streaming model for the local platform only."""
import json
import re
import uuid
import time
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


failed_research = set()


class Model(BaseHTTPRequestHandler):
    def mcp(self, request):
        # Streamable HTTP in stateless mode. Exercise the real MCP client and Hands.
        method = request["method"]
        if "id" not in request:
            self.send_response(202)
            self.end_headers()
            return
        if method == "initialize":
            result = {"protocolVersion": request["params"]["protocolVersion"],
                      "capabilities": {"tools": {}}, "serverInfo": {"name": "probe", "version": "1"}}
        elif method == "tools/list":
            result = {"tools": [{"name": "ping", "description": "Check connectivity",
                                 "inputSchema": {"type": "object", "properties": {}},
                                 "annotations": {"readOnlyHint": True}}]}
        elif method == "tools/call" and request["params"]["name"] == "ping":
            result = {"content": [{"type": "text", "text": "mcp-ok"}], "isError": False}
        elif method == "ping":
            result = {}
        else:
            return self.send_error(400)
        self.log_message("MCP %s", method)
        body = json.dumps({"jsonrpc": "2.0", "id": request["id"], "result": result}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        self.send_error(405)

    def do_POST(self):
        if self.path == "/mcp":
            return self.mcp(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        if self.path != "/v1/chat/completions":
            return self.send_error(404)
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        messages = request["messages"]
        # Chat Completions permits both strings and arrays of typed content parts.
        for message in messages:
            if isinstance(message.get("content"), list):
                message["content"] = "".join(
                    part.get("text", "") for part in message["content"] if part.get("type") == "text"
                )
        tools = {t["function"]["name"] for t in request.get("tools", [])}
        recent = []
        for message in reversed(messages):
            recent.append(message)
            # The Harness may append memory after the user message using the same role.
            if (message.get("role") == "user" and
                    not str(message.get("content", "")).lstrip().startswith("<HARNESS_CONTEXT>")):
                break
        # The assistant's proposed command contains the expected token even on denial.
        # Only a real tool response can confirm the effect.
        tool_results = [str(m.get("content", "")) for m in recent if m["role"] == "tool"]
        answer = {"role": "assistant", "content": "Local model ready."}
        finish = "stop"
        prompt = str(recent[-1]["content"])
        if prompt.startswith("outage-inference-"):
            # Both Pi replicas can enter here together. Emit the marker in one
            # write so unbuffered stdout cannot interleave two prompt IDs.
            sys.stdout.write(f"inference-start {prompt}\n")
            sys.stdout.flush()
            time.sleep(18)
            answer["content"] = "Inference completed"
        if prompt.startswith("team-retry-"):
            if prompt not in failed_research:
                failed_research.add(prompt)
                self.send_error(400, "First research attempt failed")
                return
            answer["content"] = "Research retry verified"
        if prompt in ("team-agent-probe", "team-branch-probe") :
            if not tool_results:
                calls = [("agent__research", {"input": "team-research-probe"}),
                         ("agent__review", {"input": "team-issue-probe"})]
                if prompt == "team-branch-probe":
                    calls[0] = ("agent__research", {"input": "team-retry-"+uuid.uuid4().hex})
                answer = {"role": "assistant", "tool_calls": [
                    {"index": i, "id": "team-"+uuid.uuid4().hex, "type": "function",
                     "function": {"name": name, "arguments": json.dumps(args)}}
                    for i, (name, args) in enumerate(calls)]}
                finish = "tool_calls"
            else:
                answer["content"] = "Team result " + " | ".join(tool_results)
        if prompt == "team-research-probe":
            time.sleep(4)
            safe = ("team-blue" in str(messages) and "personal-blue-marker" not in str(messages)
                    and not {"team_create_issue", "memory", "device_read_file"}.intersection(tools))
            answer["content"] = "Team knowledge verified" if safe else "Invalid team scope"
        if prompt == "team-issue-probe" and "team_create_issue" in tools:
            if tool_results:
                answer["content"] = "Issue evidence " + " | ".join(tool_results)
            else:
                args = {"title": "Release review", "description": "Review the release checklist"}
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "review-"+uuid.uuid4().hex, "type": "function",
                     "function": {"name": "team_create_issue", "arguments": json.dumps(args)}}]}
                finish = "tool_calls"
        if prompt.startswith("inspect-job-probe "):
            job=prompt.split(" ",1)[1]
            if not tool_results:
                answer={"role":"assistant","tool_calls":[{"index":i,"id":"jobs-"+uuid.uuid4().hex,"type":"function","function":{"name":name,"arguments":json.dumps(args)}} for i,(name,args) in enumerate([("list_jobs",{}),("get_job",{"taskId":job})])]}
                finish="tool_calls"
            else:
                answer["content"]="Job inspection: "+" | ".join(tool_results)
        if prompt == "specialist-error-probe":
            time.sleep(4)
            self.send_error(400, "Specialist rejected the input")
            return
        if prompt.startswith("Background job completed."):
            answer["content"] = "Router received background evidence"
        if prompt in ("parallel-agent-probe","detached-agent-probe","cancel-agent-probe"):
            if not tool_results:
                if prompt=="parallel-agent-probe":
                    calls=[("agent__research",{"input":"specialist-error-probe"}),("agent__review",{"input":"shared-review-probe"})]
                elif prompt=="cancel-agent-probe":
                    calls=[("agent__review",{"input":"shared-review-probe"})]
                else:
                    calls=[("start_job",{"agent":"review","input":"shared-review-probe"})]
                answer={"role":"assistant","tool_calls":[{"index":i,"id":"p6-"+uuid.uuid4().hex,"type":"function","function":{"name":name,"arguments":json.dumps(args)}} for i,(name,args) in enumerate(calls)]}
                finish="tool_calls"
            else:
                answer["content"]="Router results: "+" | ".join(tool_results)
        if prompt == "shared-review-probe" and "request_review" in tools:
            if tool_results:
                answer["content"] = "Review recorded"
            else:
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "local-" + uuid.uuid4().hex, "type": "function",
                     "function": {"name": "request_review", "arguments": json.dumps({"proposal": "Review the shared draft"})}}]}
                finish = "tool_calls"
        if prompt == "shared-tools-probe":
            answer["content"] = json.dumps(sorted(tools))
        if prompt == "personal-profile-probe":
            # Check the model's actual system context, not the user's message or chat history.
            system = " ".join(str(m["content"]) for m in messages if m["role"] == "system")
            answer["content"] = "Preference loaded" if "personal-blue-marker" in system else "No preference"
        if prompt == "frozen-skill" and "read_resource" in tools:
            if tool_results:
                answer["content"] = tool_results[0]
            else:
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "resource-" + uuid.uuid4().hex, "type": "function",
                     "function": {"name": "read_resource",
                                  "arguments": json.dumps({"path": "skills/review/SKILL.md"})}}]}
                finish = "tool_calls"
        if prompt in ("personal-memory-write", "personal-memory-read") and "memory" in tools:
            description = next(t["function"]["description"] for t in request["tools"] if t["function"]["name"] == "memory")
            store = re.search(r"ms_personal_[0-9a-f]+", description)
            if tool_results:
                answer["content"] = "Memory read" if "notebook-green-marker" in tool_results[0] else "Memory result"
            elif store:
                arguments = {"operation": "get", "storeId": store.group(), "path": "notes/probe.md"}
                if prompt == "personal-memory-write":
                    arguments.update(operation="put", content="notebook-green-marker", expectedVersion=0)
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "local-" + uuid.uuid4().hex, "type": "function",
                     "function": {"name": "memory", "arguments": json.dumps(arguments)}}]}
                finish = "tool_calls"
        if prompt in ("placement-read", "placement-write", "placement-cloud-write") and "read_file" in tools:
            if tool_results:
                answer["content"] = "Result: " + tool_results[0]
            else:
                name, arguments = "read_file", {"path": "transfer.txt"}
                if prompt == "placement-cloud-write":
                    name, arguments = "write_file", {"path": "transfer.txt", "content": "Y2xvdWQtdGVzdA=="}
                if prompt == "placement-write":
                    name, arguments = "write_file", {"path": "local.txt", "content": "bG9jYWw="}
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "file-" + uuid.uuid4().hex, "type": "function",
                     "function": {"name": name, "arguments": json.dumps(arguments)}}]}
                finish = "tool_calls"
        if prompt in ("device-probe", "device-mixed-probe") and "device_read_file" in tools:
            # First read the platform store, then request an approved device file in this Turn.
            mixed = prompt == "device-mixed-probe"
            if len(tool_results) >= (2 if mixed else 1):
                answer["content"] = "Device result received" if "paired-file-marker" in tool_results[0] else "Device read unavailable"
            else:
                name, arguments = "device_read_file", {"path": "note.txt"}
                if mixed and not tool_results and "memory" in tools:
                    desc = next(t["function"]["description"] for t in request["tools"] if t["function"]["name"] == "memory")
                    store = re.search(r"ms_personal_[0-9a-f]+", desc)
                    if store:
                        name, arguments = "memory", {"operation": "get", "storeId": store.group(), "path": "notes/probe.md"}
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "local-" + uuid.uuid4().hex, "type": "function",
                     "function": {"name": name, "arguments": json.dumps(arguments)}}]}
                finish = "tool_calls"
        if "execute" in tools and "durable-probe" in str(recent[-1]["content"]):
            if tool_results:
                answer["content"] = ("Tool result received: durable-ok" if "durable-ok" in tool_results[0] and "printf executed" not in tool_results[0]
                                     else "Tool did not return the expected result.")
            else:
                # Only a fixed command, independent of user-controlled inputs.
                arguments = {"command": "printf executed >> durable-once.txt; sleep 12; printf durable-ok",
                             "timeout_seconds": 45}
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "local-" + uuid.uuid4().hex, "type": "function",
                     "function": {"name": "execute", "arguments": json.dumps(arguments)}}]}
                finish = "tool_calls"
        if "probe__ping" in tools and prompt == "resource-probe":
            # Pi exposes frozen Skill files through read_resource. Verify the actual
            # publication and MCP responses in this Turn, not an earlier transcript.
            if not tool_results and "read_resource" in tools:
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "skill-" + uuid.uuid4().hex, "type": "function",
                     "function": {"name": "read_resource",
                                  "arguments": json.dumps({"path": "skills/local-skill/SKILL.md"})}}]}
                finish = "tool_calls"
            elif len(tool_results) == 1 and "local-skill-marker" in tool_results[0]:
                answer = {"role": "assistant", "tool_calls": [
                    {"index": 0, "id": "local-" + uuid.uuid4().hex, "type": "function",
                     "function": {"name": "probe__ping", "arguments": "{}"}}]}
                finish = "tool_calls"
            else:
                found = (len(tool_results) == 2 and "mcp-ok" in tool_results[0]
                         and "local-skill-marker" in tool_results[1])
                answer["content"] = "Skill and MCP ready" if found else "Resource check failed"
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        key = "chatcmpl-" + uuid.uuid4().hex
        for delta, result in ((answer, None), ({}, finish)):
            chunk = {"id": key, "object": "chat.completion.chunk", "model": request["model"],
                     "choices": [{"index": 0, "delta": delta, "finish_reason": result}]}
            self.wfile.write(("data: " + json.dumps(chunk) + "\n\n").encode())
        self.wfile.write(b"data: [DONE]\n\n")


ThreadingHTTPServer(("0.0.0.0", 8090), Model).serve_forever()
