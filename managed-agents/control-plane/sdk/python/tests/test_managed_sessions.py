# Copyright 2024-2026 the original author or authors.
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#     http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import io
import json
from contextlib import contextmanager
import pytest
from managed_agents import ServiceClient, service

def test_durable_requests_preserve_identity_and_receipts(monkeypatch):
    calls=[]
    @contextmanager
    def respond(request, timeout):
        calls.append(request)
        assert request.get_header("X-api-key") == "original"
        assert request.get_header("X-managed-agents-internal-token") is None
        assert request.get_header("Managed-agents-extensions") is None
        yield io.BytesIO(b'{}')
    monkeypatch.setattr(service,"urlopen",respond)
    client=ServiceClient("http://fixture",api_key="original").managed_sessions()
    client.create_session({"agent":"agent"},idempotency_key="create")
    client.submit("session/one","hello",idempotency_key="submit")
    assert calls[-1].full_url=="http://fixture/v1/sessions/session%2Fone/requests"
    assert json.loads(calls[-1].data)=={"operation":"submit","payload":{"input":"hello"}}
    assert calls[-1].get_header("Idempotency-key")=="submit"
    client.respond("session","run","interaction:question",True,idempotency_key="approval")
    client.restore("session",42,43,idempotency_key="restore")
    assert json.loads(calls[-1].data)=={"operation":"restore","payload":{"position":42,"expectedPosition":43}}
    client.events("session",cursor="opaque")
    assert "cursor=opaque" in calls[-1].full_url
    with pytest.raises(ValueError):client.submit("session","hello",idempotency_key="")
    client.respond("session","run","interaction-id",{"result":"done"},idempotency_key="result")
    assert json.loads(calls[-1].data)=={"operation":"respond","payload":{"runId":"run","interactionId":"interaction-id","response":{"result":"done"}}}

def test_durable_sse_scope_schema_and_large_sequence(monkeypatch):
    event={"schemaVersion":"1","eventId":"event","session":{"namespace":"namespace","sessionId":"session"},"runId":"run","sequence":"9007199254740993","cursor":"next","type":"run.succeeded","data":{}}
    @contextmanager
    def respond(request, timeout):
        assert request.get_header("Last-event-id")=="previous"
        yield io.BytesIO(("data: "+json.dumps(event)+"\n\n").encode())
    monkeypatch.setattr(service,"urlopen",respond)
    client=ServiceClient("http://fixture",api_key="original").managed_sessions()
    assert list(client.stream("session",cursor="previous"))[0]["sequence"]=="9007199254740993"
    with pytest.raises(ValueError,match="another Session"):list(client.stream("foreign",cursor="previous"))
    for bad in [9007199254740993, "１２", ""]:
        event["sequence"] = bad
        with pytest.raises(ValueError, match="Unsupported"):
            list(client.stream("session", cursor="previous"))
    event["sequence"] = "9007199254740993"
    event["schemaVersion"]="other"
    with pytest.raises(ValueError,match="Unsupported"):list(client.stream("session",cursor="previous"))


def test_midstream_resync_requires_snapshot(monkeypatch):
    @contextmanager
    def respond(request, timeout):
        yield io.BytesIO(b'event: resync\ndata: {}\n\n')
    monkeypatch.setattr(service, "urlopen", respond)
    client = ServiceClient("http://fixture", api_key="original").managed_sessions()
    with pytest.raises(ValueError, match="fresh snapshot"):
        list(client.stream("session", cursor="expired"))
