# Copyright 2024-2026 the original author or authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#     http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

from __future__ import annotations

from typing import Any, Iterator
from urllib.parse import quote, urlencode

ROOT = "/v1/sessions"

def _segment(value: str) -> str:
    if not isinstance(value, str) or not value.strip() or value in {".", ".."}:
        raise ValueError("invalid Session ID")
    return quote(value, safe="")

def _key(value: str) -> str:
    if not isinstance(value, str) or not value.strip() or len(value) > 256:
        raise ValueError("Idempotency-Key needs 1..256 characters")
    return value

class ManagedSessionClient:
    """Durable Java Managed API; obtained from ServiceClient.managed_sessions()."""
    def __init__(self, transport):
        self._transport = transport

    def create_session(self, definition: dict, *, idempotency_key: str) -> dict:
        return self._transport._request_at(ROOT, "POST", "", definition, _key(idempotency_key))

    def session(self, session: str) -> dict:
        return self._transport._request_at(ROOT, "GET", "/" + _segment(session))

    def sessions(self, *, after: str = "", limit: int = 100) -> dict:
        return self._transport._request_at(ROOT, "GET", "?" + urlencode({"after": after, "limit": limit}))

    def request(self, session: str, operation: str, payload: Any, *, idempotency_key: str) -> Any:
        return self._transport._request_at(ROOT, "POST", "/" + _segment(session) + "/requests",
            {"operation": operation, "payload": payload}, _key(idempotency_key))

    def submit(self, session: str, input: str | dict, *, idempotency_key: str) -> dict:
        return self.request(session, "submit", {"input": input}, idempotency_key=idempotency_key)

    def run(self, session: str, run_id: str) -> dict:
        return self.request(session, "run", {"runId": run_id}, idempotency_key="read")

    def snapshot(self, session: str) -> dict:
        return self.request(session, "snapshot", {}, idempotency_key="read")

    def capabilities(self, session: str) -> dict:
        return self.request(session, "capabilities", {}, idempotency_key="read")

    def cancel(self, session: str, run_id: str, *, idempotency_key: str) -> dict:
        return self.request(session, "cancel", {"runId": run_id}, idempotency_key=idempotency_key)

    def signal(self, session: str, run_id: str, key: str, value: Any, *, idempotency_key: str) -> dict:
        return self.request(session, "signal", {"runId": run_id, "key": key, "value": value}, idempotency_key=idempotency_key)

    def respond(self, session: str, run_id: str, interaction_id: str, response: Any, *, idempotency_key: str) -> dict:
        return self.request(session, "respond", {"runId": run_id, "interactionId": interaction_id, "response": response}, idempotency_key=idempotency_key)

    def steer(self, session: str, run_id: str, input: str | dict, *, idempotency_key: str) -> dict:
        return self.request(session, "steer", {"runId": run_id, "input": input}, idempotency_key=idempotency_key)

    def inject(self, session: str, run_id: str, input: str | dict, *, idempotency_key: str) -> dict:
        return self.request(session, "inject", {"runId": run_id, "input": input}, idempotency_key=idempotency_key)

    def resume(self, session: str, run_id: str, waiting_key: str, expected_revision: int, *, idempotency_key: str) -> dict:
        return self.request(session, "resume", {"runId": run_id, "waitingKey": waiting_key, "expectedRevision": expected_revision}, idempotency_key=idempotency_key)

    def restore(self, session: str, position: int, expected_position: int, *, idempotency_key: str) -> dict:
        return self.request(session, "restore", {"position": position, "expectedPosition": expected_position}, idempotency_key=idempotency_key)

    def fork(self, session: str, position: int, target_session_id: str, *, idempotency_key: str) -> dict:
        return self.request(session, "fork", {"position": position, "targetSessionId": target_session_id}, idempotency_key=idempotency_key)

    def events(self, session: str, *, cursor: str | None = None, limit: int = 100) -> dict:
        if type(limit) is not int or not 1 <= limit <= 1000: raise ValueError("invalid page limit")
        return self._transport._request_at(ROOT, "GET", "/" + _segment(session) + "/events?" + urlencode({"limit": limit, **({"cursor": cursor} if cursor is not None else {})}))

    def stream(self, session: str, *, cursor: str = "") -> Iterator[dict]:
        for event in self._transport._stream_at(ROOT, "/" + _segment(session) + "/events/stream", cursor):
            if event["session"]["sessionId"] != session: raise ValueError("event belongs to another Session")
            yield event
