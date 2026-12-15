// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//     http://www.apache.org/licenses/LICENSE-2.0
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package httpapi

import (
	"encoding/json"
	"testing"
)

func TestNativeSessionEventEnvelopeRejectsForeignAndUnframedData(t *testing.T) {
	valid := map[string]any{"schemaVersion": "1", "session": map[string]any{"namespace": "n", "sessionId": "session"}, "runId": "native-run", "eventId": "fact", "type": "message.completed", "sequence": "2", "cursor": "next", "data": map[string]any{"messageId": "message", "message": map[string]any{"role": "assistant", "content": []any{}}}}
	encode := func(event map[string]any, cursor string) json.RawMessage {
		raw, _ := json.Marshal(map[string]any{"events": []any{event}, "cursor": cursor, "highWatermark": "2"})
		return raw
	}
	for _, change := range []func(map[string]any){
		func(e map[string]any) { e["session"] = map[string]any{"sessionId": "other"} },
		func(e map[string]any) { e["type"] = "message.completed\nevent: forged" },
		func(e map[string]any) { delete(e, "cursor") },
		func(e map[string]any) { e["schemaVersion"] = "2" },
	} {
		event := map[string]any{}
		for k, v := range valid {
			event[k] = v
		}
		change(event)
		if _, err := decodeNativeSessionEvents("session", encode(event, "next"), "same"); err == nil {
			t.Fatalf("invalid envelope accepted: %v", event)
		}
	}
	page, err := decodeNativeSessionEvents("session", encode(valid, "next"), "same")
	if err != nil || len(page.Data) != 1 || page.Data[0]["id"] != "fact" || page.Data[0]["cursor"] != "next" || page.Data[0]["data"].(map[string]any)["turn_id"] != "native-run" {
		t.Fatalf("Durable identity changed: %+v %v", page, err)
	}
	if _, err = decodeNativeSessionEvents("session", json.RawMessage(`{"events":[],"cursor":"same","highWatermark":"2"}`), "same"); err != nil {
		t.Fatalf("idle page rejected: %v", err)
	}
}
