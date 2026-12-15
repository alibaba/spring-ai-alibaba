/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package product

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/runtimeprotocol"
)

// ManagedServiceError retains the upstream HTTP status for authenticated native runtime calls.
type ManagedServiceError struct {
	StatusCode int
	Message    string
}

func (e *ManagedServiceError) Error() string {
	return fmt.Sprintf("managed service API HTTP %d: %s", e.StatusCode, e.Message)
}

// ManagedRuntimeCall carries authenticated origin context, not a replacement owner identity.
type ManagedRuntimeCall struct {
	Context   runtimeprotocol.Context `json:"context"`
	Operation string                  `json:"operation"`
	Payload   any                     `json:"payload,omitempty"`
	After     string                  `json:"after,omitempty"`
	Limit     int                     `json:"limit,omitempty"`
}

func (s *Server) ManagedRuntimeRequest(ctx context.Context, owner string, call ManagedRuntimeCall) (json.RawMessage, error) {
	if err := validateManagedOrigin(owner, call.Context); err != nil {
		return nil, err
	}
	if strings.TrimSpace(call.Operation) == "" {
		return nil, fmt.Errorf("Managed runtime operation is required")
	}
	endpoint := "/internal/platform/sessions/request"
	payload := map[string]any{}
	if call.Payload != nil {
		raw, err := json.Marshal(call.Payload)
		if err != nil {
			return nil, err
		}
		decoder := json.NewDecoder(bytes.NewReader(raw))
		decoder.UseNumber()
		if err = decoder.Decode(&payload); err != nil {
			return nil, err
		}
	}
	if call.Context.TurnID != nil {
		payload["runId"] = *call.Context.TurnID
	}
	if call.Limit > 0 {
		payload["limit"] = call.Limit
	}
	if call.Operation == "events" {
		if call.After == "" {
			payload["cursor"] = nil
		} else {
			payload["cursor"] = call.After
		}
	}
	if call.Operation == "submit" {
		input, err := DurableInput(payload["input"])
		if err != nil {
			return nil, err
		}
		payload["input"] = input
	}
	return s.managedRuntimePost(ctx, owner, endpoint, map[string]any{
		"context": call.Context, "operation": call.Operation, "payload": payload,
	})
}

// DurableInput translates the public product message into the universal Durable content contract.
// This is an admission boundary, not a native SessionLog or checkpoint representation.
func DurableInput(value any) (any, error) {
	if text, ok := value.(string); ok {
		return text, nil
	}
	raw, err := json.Marshal(value)
	if err != nil {
		return nil, err
	}
	var input map[string]any
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	if err = decoder.Decode(&input); err != nil {
		return nil, err
	}
	if input["schemaVersion"] == "1" {
		return input, nil
	}
	if message, ok := input["message"].(string); ok && len(input) == 1 {
		return message, nil
	}
	messages, ok := input["input"].([]any)
	if !ok || len(messages) != 1 {
		return nil, fmt.Errorf("one user message is required")
	}
	message, ok := messages[0].(map[string]any)
	if !ok || message["role"] != "user" {
		return nil, fmt.Errorf("only user input can be admitted")
	}
	content, ok := message["content"].([]any)
	if !ok || len(content) == 0 {
		return nil, fmt.Errorf("message content is required")
	}
	return map[string]any{"schemaVersion": "1", "content": content}, nil
}

// ManagedRuntimeProvision stores a fixed definition in Agent Service; no HarnessRuntime bootstrap is involved.
func (s *Server) UsesAgentService() bool { return strings.TrimSpace(s.cfg.AgentServiceURL) != "" }

func (s *Server) ManagedBinding(ctx context.Context, request any) (json.RawMessage, error) {
	return s.managedRuntimePost(ctx, "", "/internal/platform/sessions/binding", request)
}

func (s *Server) ManagedRuntimeProvision(ctx context.Context, owner string, admission runtimeprotocol.RuntimeSessionAdmission) (json.RawMessage, error) {
	if err := validateManagedOrigin(owner, admission.Bootstrap.Context); err != nil {
		return nil, err
	}
	if admission.Bootstrap.RuntimeKind != "managed" {
		return nil, fmt.Errorf("invalid Managed resource admission")
	}
	return s.managedRuntimePost(ctx, owner, "/internal/platform/sessions/provision", map[string]any{
		"context": admission.Bootstrap.Context, "configuration": admission.Bootstrap.Configuration,
		"policy": admission.Policy, "view": admission.PublicView,
	})
}

func validateManagedOrigin(owner string, origin runtimeprotocol.Context) error {
	if err := origin.Validate(); err != nil {
		return err
	}
	if strings.TrimSpace(owner) == "" || origin.PermissionExpiresAt <= time.Now().UnixMilli() {
		return fmt.Errorf("Managed runtime owner and valid context are required")
	}
	if internal, ok := origin.Actor["internal"].(bool); !ok || internal {
		return fmt.Errorf("Managed runtime must retain the original Actor")
	}
	if user, ok := origin.Actor["user"].(string); !ok || user == "" {
		return fmt.Errorf("Managed runtime Actor is required")
	}
	if _, ok := origin.Actor["key_hash"].(string); !ok {
		return fmt.Errorf("Managed runtime Actor key hash is required")
	}
	return nil
}

// ManagedRuntimeUpload stores immutable bytes through the same authorized platform request boundary.
func (s *Server) ManagedRuntimeUpload(ctx context.Context, owner string, origin runtimeprotocol.Context, name, media string, body io.Reader) (json.RawMessage, error) {
	if body == nil || name == "" {
		return nil, fmt.Errorf("file name and content are required")
	}
	content, err := io.ReadAll(io.LimitReader(body, (8<<20)+1))
	if err != nil {
		return nil, err
	}
	if len(content) > 8<<20 {
		return nil, fmt.Errorf("file exceeds 8 MiB")
	}
	if media == "" {
		media = "application/octet-stream"
	}
	return s.ManagedRuntimeRequest(ctx, owner, ManagedRuntimeCall{Context: origin, Operation: "file.put", Payload: map[string]any{
		"name": name, "mediaType": media, "base64": base64.StdEncoding.EncodeToString(content),
	}})
}

func (s *Server) ManagedRuntimeFileContent(ctx context.Context, owner string, origin runtimeprotocol.Context, file string) (*http.Response, error) {
	raw, err := s.ManagedRuntimeRequest(ctx, owner, ManagedRuntimeCall{Context: origin, Operation: "file.content", Payload: map[string]any{"id": file}})
	if err != nil {
		return nil, err
	}
	var value struct {
		Name      string
		MediaType string
		Size      int64
		Base64    string
		SHA256    string
	}
	if err = json.Unmarshal(raw, &value); err != nil {
		return nil, err
	}
	if value.Size < 0 || value.Size > 8<<20 {
		return nil, fmt.Errorf("invalid file size")
	}
	content, err := base64.StdEncoding.DecodeString(value.Base64)
	if err != nil || int64(len(content)) != value.Size {
		return nil, fmt.Errorf("file content size differs")
	}
	digest := sha256.Sum256(content)
	if hex.EncodeToString(digest[:]) != value.SHA256 {
		return nil, fmt.Errorf("file content digest differs")
	}
	return &http.Response{StatusCode: http.StatusOK, ContentLength: value.Size, Body: io.NopCloser(bytes.NewReader(content)),
		Header: http.Header{"Content-Type": []string{value.MediaType}, "Content-Disposition": []string{"attachment; filename*=UTF-8''" + url.PathEscape(value.Name)}}}, nil
}

func (s *Server) managedRuntimePost(ctx context.Context, owner, path string, body any) (json.RawMessage, error) {
	raw, err := json.Marshal(body)
	if err != nil {
		return nil, err
	}
	if len(raw) > 16<<20 {
		return nil, fmt.Errorf("Managed runtime request exceeds 16 MiB")
	}
	req, err := s.managedRuntimeHttpRequest(ctx, owner, path, bytes.NewReader(raw))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	return s.managedRuntimeResponse(req, 15*time.Second)
}

func (s *Server) managedRuntimeHttpRequest(ctx context.Context, owner, path string, body io.Reader) (*http.Request, error) {
	if strings.TrimSpace(s.cfg.AgentServiceURL) == "" {
		return nil, fmt.Errorf("Managed Agent Service URL is not configured")
	}
	endpoint := strings.TrimRight(s.cfg.AgentServiceURL, "/") + path
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Managed-Agents-Internal-Token", s.cfg.InternalToken)
	req.Header.Set("X-Managed-Agents-Internal-User", owner)
	return req, nil
}

func (s *Server) managedRuntimeResponse(req *http.Request, timeout time.Duration) (json.RawMessage, error) {
	client := &http.Client{Timeout: timeout, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	response, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	maximum := int64(16 << 20)
	if response.StatusCode >= 300 {
		maximum = 1 << 20
	}
	payload, err := io.ReadAll(io.LimitReader(response.Body, maximum+1))
	if err != nil {
		return nil, err
	}
	if int64(len(payload)) > maximum {
		return nil, fmt.Errorf("Managed runtime response exceeds its byte limit")
	}
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return nil, &ManagedServiceError{StatusCode: response.StatusCode, Message: string(payload)}
	}
	if !json.Valid(payload) {
		return nil, fmt.Errorf("Managed runtime returned invalid JSON")
	}
	return payload, nil
}
