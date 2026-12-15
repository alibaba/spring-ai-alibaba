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

package product

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"testing"
	"time"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/runtimeprotocol"
)

func TestManagedRuntimeUploadRetainsBinaryContentAndBoundContext(t *testing.T) {
	origin := runtimeCall().Context
	content := bytes.Repeat([]byte{0, 1, 255, 42}, 768*1024)
	count := 0
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		count++
		if r.URL.Path != "/internal/platform/sessions/request" {
			t.Fatal(r.URL)
		}
		var call ManagedRuntimeCall
		if json.NewDecoder(r.Body).Decode(&call) != nil || call.Context.Actor["user"] != "alice" || call.Context.CommandID != origin.CommandID || call.Operation != "file.put" {
			t.Fatal(call)
		}
		payload := call.Payload.(map[string]any)
		data, err := base64.StdEncoding.DecodeString(payload["base64"].(string))
		if err != nil || !bytes.Equal(content, data) || payload["name"] != "文件 name.bin" {
			t.Fatal("file content or name changed")
		}
		_, _ = w.Write([]byte(`{"id":"file","size":3145728}`))
	}))
	defer server.Close()
	client := &Server{cfg: Config{AgentServiceURL: server.URL, InternalToken: "internal-test"}}
	response, err := client.ManagedRuntimeUpload(t.Context(), "resource-owner", origin, "文件 name.bin", "application/octet-stream", bytes.NewReader(content))
	if err != nil || !bytes.Contains(response, []byte(`"id":"file"`)) {
		t.Fatal(err, string(response))
	}
	if _, err = client.ManagedRuntimeUpload(t.Context(), "resource-owner", origin, "file", "", bytes.NewReader(make([]byte, (8<<20)+1))); err == nil || count != 1 {
		t.Fatal("oversized file reached runtime")
	}
}

func runtimeCall() ManagedRuntimeCall {
	return ManagedRuntimeCall{Context: runtimeprotocol.Context{Version: 1, Tenant: "tenant", Namespace: "namespace", SessionID: "session one", CommandID: "original-key", TraceID: "trace",
		Actor: map[string]any{"user": "alice", "key_hash": "", "internal": false}, PermissionExpiresAt: time.Now().Add(time.Minute).UnixMilli()},
		Operation: "submit", Payload: map[string]any{"input": map[string]any{"message": "task"}}}
}

func TestManagedRuntimeTransportRetainsOriginalScopeActorAndCommand(t *testing.T) {
	call := runtimeCall()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.EscapedPath() != "/internal/platform/sessions/request" {
			t.Errorf("unexpected runtime path: %s %s", r.Method, r.URL.EscapedPath())
		}
		if r.Header.Get("X-Managed-Agents-Internal-Token") != "internal-test" || r.Header.Get("X-Managed-Agents-Internal-User") != "resource-owner" || r.Header.Get("X-API-Key") != "" {
			t.Errorf("unexpected transport identity: %v", r.Header)
		}
		var received ManagedRuntimeCall
		if err := json.NewDecoder(r.Body).Decode(&received); err != nil {
			t.Fatal(err)
		}
		if received.Context.Tenant != call.Context.Tenant || received.Context.Namespace != call.Context.Namespace || received.Context.Actor["user"] != "alice" || received.Context.CommandID != "original-key" || received.Operation != "submit" {
			t.Fatalf("original context changed: %+v", received)
		}
		if received.Payload.(map[string]any)["input"] != "task" {
			t.Fatal("product input was not admitted into the Durable format")
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"requestId":"original-key","runId":"run"}`))
	}))
	defer server.Close()
	client := &Server{cfg: Config{AgentServiceURL: server.URL, DataURL: server.URL + "/wrong-dataplane", InternalToken: "internal-test"}}
	result, err := client.ManagedRuntimeRequest(context.Background(), "resource-owner", call)
	if err != nil || string(result) != `{"requestId":"original-key","runId":"run"}` {
		t.Fatalf("request failed: %s %v", result, err)
	}
}

func TestManagedRuntimeRejectsMissingOriginAndExpiredContextBeforeSending(t *testing.T) {
	count := 0
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { count++; _, _ = w.Write([]byte(`{}`)) }))
	defer server.Close()
	client := &Server{cfg: Config{AgentServiceURL: server.URL, DataURL: server.URL + "/wrong-dataplane"}}
	for _, change := range []func(*ManagedRuntimeCall){
		func(call *ManagedRuntimeCall) { call.Context.PermissionExpiresAt = 1 },
		func(call *ManagedRuntimeCall) { call.Context.Actor = map[string]any{"user": "alice", "internal": true} },
		func(call *ManagedRuntimeCall) { call.Context.Actor = nil },
		func(call *ManagedRuntimeCall) { call.Context.Namespace = "" },
	} {
		call := runtimeCall()
		change(&call)
		if _, err := client.ManagedRuntimeRequest(context.Background(), "resource-owner", call); err == nil {
			t.Fatal("invalid context accepted")
		}
	}
	if count != 0 {
		t.Fatal("invalid origin reached the runtime")
	}
}

func TestManagedRuntimeDoesNotFollowRedirectsAndPreservesStructuredStatus(t *testing.T) {
	forwarded := 0
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { forwarded++; _, _ = w.Write([]byte(`{}`)) }))
	defer target.Close()
	status := http.StatusTemporaryRedirect
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Location", target.URL)
		w.WriteHeader(status)
		_, _ = w.Write([]byte(`{"error":{"code":"admission_limited"}}`))
	}))
	defer server.Close()
	client := &Server{cfg: Config{AgentServiceURL: server.URL, DataURL: server.URL + "/wrong-dataplane", InternalToken: "internal-test"}}
	for _, value := range []int{http.StatusTemporaryRedirect, http.StatusTooManyRequests} {
		status = value
		_, err := client.ManagedRuntimeRequest(context.Background(), "resource-owner", runtimeCall())
		var failure *ManagedServiceError
		if !errors.As(err, &failure) || failure.StatusCode != value {
			t.Fatalf("HTTP status lost: %v", err)
		}
	}
	if forwarded != 0 {
		t.Fatal("internal credentials followed a redirect")
	}
}

// Invoked by the Agent Service HTTP fixture: real Go HTTP transport reaches the Java role/context gate.
func TestManagedRuntimeLiveAgentService(t *testing.T) {
	endpoint := os.Getenv("MANAGED_AGENTS_AGENT_SERVICE_TEST_URL")
	if endpoint == "" {
		t.Skip("Agent Service-owned loopback fixture is not running")
	}
	var origin runtimeprotocol.Context
	if err := json.Unmarshal([]byte(os.Getenv("MANAGED_AGENTS_AGENT_SERVICE_TEST_CONTEXT")), &origin); err != nil {
		t.Fatal(err)
	}
	client := &Server{cfg: Config{AgentServiceURL: endpoint, InternalToken: os.Getenv("MANAGED_AGENTS_AGENT_SERVICE_TEST_TOKEN")}}
	upload := origin
	upload.CommandID = "go-file"
	data := bytes.Repeat([]byte("file-data"), 384*1024)
	file, err := client.ManagedRuntimeUpload(t.Context(), "owner", upload, "Go file.bin", "application/octet-stream", bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	var metadata struct {
		ID   string `json:"id"`
		Size int    `json:"size"`
	}
	if json.Unmarshal(file, &metadata) != nil || metadata.ID == "" || metadata.Size != len(data) {
		t.Fatalf("file metadata: %s", file)
	}
	replayed, err := client.ManagedRuntimeUpload(t.Context(), "owner", upload, "Go file.bin", "application/octet-stream", bytes.NewReader(data))
	if err != nil || !bytes.Equal(file, replayed) {
		t.Fatalf("file retry changed: %s %v", replayed, err)
	}
	call := ManagedRuntimeCall{Context: origin, Operation: "submit", Payload: map[string]any{"input": map[string]any{"input": []any{map[string]any{"role": "user", "content": []any{map[string]any{"type": "text", "text": "Go RPC request"}}}}}}}
	first, err := client.ManagedRuntimeRequest(t.Context(), "owner", call)
	if err != nil {
		t.Fatal(err)
	}
	var turn struct {
		ID string `json:"runId"`
	}
	if err := json.Unmarshal(first, &turn); err != nil || turn.ID == "" {
		t.Fatalf("missing Turn receipt: %s %v", first, err)
	}
	second, err := client.ManagedRuntimeRequest(t.Context(), "owner", call)
	if err != nil || string(first) != string(second) {
		t.Fatalf("Turn retry changed: %s %s %v", first, second, err)
	}
	call.Context.TurnID = &turn.ID
	call.Context.CommandID = "go-input"
	call.Operation = "signal"
	call.Payload = map[string]any{"key": "x.context", "value": "Go context"}
	input, err := client.ManagedRuntimeRequest(t.Context(), "owner", call)
	if err != nil {
		t.Fatal(err)
	}
	var receipt struct {
		ID     string `json:"requestId"`
		Status string `json:"status"`
	}
	if err := json.Unmarshal(input, &receipt); err != nil || receipt.ID == "" || receipt.Status != "accepted" {
		t.Fatalf("unexpected Input receipt: %s %v", input, err)
	}
	call.Context.CommandID = "go-read"
	call.Operation = "receipt"
	call.Payload = map[string]any{"requestId": receipt.ID}
	read, err := client.ManagedRuntimeRequest(t.Context(), "owner", call)
	if err != nil || !bytes.Contains(read, []byte(receipt.ID)) {
		t.Fatalf("Input query changed: %s %s %v", input, read, err)
	}
	call.Context.CommandID = "go-cancel"
	call.Operation = "cancel"
	call.Payload = map[string]any{}
	if _, err = client.ManagedRuntimeRequest(t.Context(), "owner", call); err != nil {
		t.Fatal(err)
	}
	response, err := client.ManagedRuntimeFileContent(t.Context(), "owner", origin, metadata.ID)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	actual, err := io.ReadAll(response.Body)
	if err != nil || !bytes.Equal(actual, data) {
		t.Fatal("file roundtrip differs", err)
	}

}

func TestManagedRuntimeDownloadRetainsBinaryAndRejectsInvalidResponses(t *testing.T) {
	content := bytes.Repeat([]byte{0, 255, 1, 42}, 768*1024)
	digest := sha256.Sum256(content)
	for _, mode := range []string{"valid", "forbidden", "redirect", "oversized", "corrupted"} {
		t.Run(mode, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				var call ManagedRuntimeCall
				_ = json.NewDecoder(r.Body).Decode(&call)
				if call.Operation != "file.content" || call.Context.Actor["user"] != "alice" {
					t.Fatal(call)
				}
				if mode == "forbidden" {
					w.WriteHeader(403)
					_, _ = w.Write([]byte(`{}`))
					return
				}
				if mode == "redirect" {
					w.WriteHeader(302)
					_, _ = w.Write([]byte(`{}`))
					return
				}
				size := len(content)
				hash := hex.EncodeToString(digest[:])
				if mode == "oversized" {
					size = (8 << 20) + 1
				}
				if mode == "corrupted" {
					hash = "wrong"
				}
				_ = json.NewEncoder(w).Encode(map[string]any{"id": "file", "size": size, "sha256": hash, "base64": base64.StdEncoding.EncodeToString(content), "mediaType": "application/octet-stream", "name": "file.bin"})
			}))
			defer server.Close()
			client := &Server{cfg: Config{AgentServiceURL: server.URL, InternalToken: "token"}}
			response, err := client.ManagedRuntimeFileContent(t.Context(), "owner", runtimeCall().Context, "file")
			if mode != "valid" {
				if err == nil {
					response.Body.Close()
					t.Fatal("invalid file accepted")
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			defer response.Body.Close()
			data, err := io.ReadAll(response.Body)
			if err != nil || !bytes.Equal(data, content) {
				t.Fatal("binary changed", err)
			}
		})
	}
}
