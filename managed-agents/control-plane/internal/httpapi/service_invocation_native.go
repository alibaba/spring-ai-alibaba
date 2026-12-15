/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	model "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/controlplane/model"
	serviceapi "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/invocation"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/product"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/runtimeprotocol"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
	"github.com/google/uuid"
)

var errNativeActionNotPending = errors.New("native action is no longer pending")

type serviceNativeTurn struct {
	ID      string                  `json:"runId"`
	Owner   string                  `json:"owner"`
	Context runtimeprotocol.Context `json:"context"`
}

func (s *Server) nativeServiceTurn(ctx context.Context, ep *model.Endpoint, inv *model.EndpointInvocation) (serviceNativeTurn, error) {
	item, err := s.store.KV().Get(ctx, ep.Tenant, "service-api/native-turns", inv.ID.String())
	if err != nil {
		return serviceNativeTurn{}, err
	}
	var turn serviceNativeTurn
	err = json.Unmarshal(item.Value, &turn)
	return turn, err
}
func (s *Server) acceptNativeServiceTurn(ctx context.Context, ep *model.Endpoint, inv *model.EndpointInvocation, owner, message string) error {
	if s.product == nil {
		return fmt.Errorf("managed runtime unavailable")
	}
	origin, err := s.ensureNativeRuntimeSession(ctx, ep, inv, owner)
	if err != nil {
		return err
	}
	var body any = map[string]any{"message": message}
	if frozen := serviceapi.ContextContract(ctx); frozen != nil && frozen.PublicSessionID != uuid.Nil {
		body = inv.Input
	}
	raw, err := s.product.ManagedRuntimeRequest(ctx, owner, product.ManagedRuntimeCall{Context: origin, Operation: "submit", Payload: map[string]any{"input": body}})
	if err != nil {
		return err
	}
	var turn serviceNativeTurn
	if err = json.Unmarshal(raw, &turn); err != nil {
		return err
	}
	if turn.ID == "" {
		return fmt.Errorf("managed runtime did not return a turn ID")
	}
	turn.Owner = owner
	turn.Context = origin
	raw, err = json.Marshal(turn)
	if err != nil {
		return err
	}
	_, err = s.store.KV().Put(ctx, ep.Tenant, "service-api/native-turns", inv.ID.String(), raw)
	return err
}
func (s *Server) nativeServiceSnapshot(ctx context.Context, inv *model.EndpointInvocation, turn serviceNativeTurn) (map[string]any, error) {
	raw, err := s.nativeRuntimeRequest(ctx, turn, product.ManagedRuntimeCall{Operation: "snapshot", Limit: 256})
	if err != nil {
		return nil, err
	}
	var snapshot map[string]any
	if err = json.Unmarshal(raw, &snapshot); err != nil {
		return nil, err
	}

	return snapshot, nil
}
func (s *Server) refreshNativeServiceTurn(ctx context.Context, ep *model.Endpoint, inv *model.EndpointInvocation) (*model.EndpointInvocation, error) {
	turn, err := s.nativeServiceTurn(ctx, ep, inv)
	if err == store.ErrNotFound {
		return inv, nil
	}
	if err != nil {
		return nil, err
	}
	if s.product == nil {
		return inv, nil
	}
	raw, err := s.nativeRuntimeRequest(ctx, turn, product.ManagedRuntimeCall{Operation: "run"})
	if err != nil {
		return nil, err
	}
	var native struct {
		Status string `json:"status"`
		Error  string `json:"error"`
	}
	if err = json.Unmarshal(raw, &native); err != nil {
		return nil, err
	}
	old := inv.Status
	switch native.Status {
	case "QUEUED":
		inv.Status = model.EndpointInvocationDispatching
	case "RUNNING":
		inv.Status = model.EndpointInvocationRunning
	case "WAITING":
		inv.Status = model.EndpointInvocationWaiting
	case "SUCCEEDED":
		snapshot, err := s.nativeServiceSnapshot(ctx, inv, turn)
		if err != nil {
			return nil, err
		}
		answer := nativeServiceTurnAnswer(snapshot, turn.ID)
		inv.Result, _ = json.Marshal(answer)
		inv.Status = model.EndpointInvocationCompleted
		serviceapi.CompleteResult(ep, inv, inv.Result)
	case "FAILED":
		inv.Status = model.EndpointInvocationFailed
		inv.ErrorCode = native.Error
	case "CANCELLED":
		inv.Status = model.EndpointInvocationCancelled
	}
	if old == model.EndpointInvocationCancelRequested && !serviceapi.Terminal(inv.Status) {
		inv.Status = old
	}
	if serviceapi.Terminal(inv.Status) {
		if inv.ErrorCode == "endpoint_timeout" {
			inv.Status = model.EndpointInvocationTimedOut
		}
		now := time.Now().UTC()
		inv.CompletedAt = &now
	}
	if old == inv.Status {
		return inv, nil
	}
	return s.store.Endpoints().UpdateInvocation(ctx, inv)
}

// A final answer comes from the authoritative Durable Run output, never a preview delta.
func nativeServiceTurnAnswer(snapshot map[string]any, turnID string) string {
	runs, _ := snapshot["runs"].([]any)
	for _, value := range runs {
		run, _ := value.(map[string]any)
		if run["runId"] != turnID {
			continue
		}
		if text, ok := run["output"].(string); ok {
			return text
		}
		output, _ := run["output"].(map[string]any)
		if text, ok := output["text"].(string); ok {
			return text
		}
		var answer strings.Builder
		content, _ := output["content"].([]any)
		for _, part := range content {
			block, _ := part.(map[string]any)
			if block["type"] == "text" {
				text, _ := block["text"].(string)
				answer.WriteString(text)
			}
		}
		return answer.String()
	}
	return ""
}

func (s *Server) nativeServiceAction(ctx context.Context, ep *model.Endpoint, inv *model.EndpointInvocation, cmd *serviceCommand, in serviceActionInput, apply bool) error {
	turn, err := s.nativeServiceTurn(ctx, ep, inv)
	if err != nil {
		return err
	}
	return s.nativeActionOnTurn(ctx, ep, inv, turn, cmd, in, strings.TrimPrefix(in.RequestID, "native:"), apply)
}

func (s *Server) nativeActionOnTurn(ctx context.Context, ep *model.Endpoint, inv *model.EndpointInvocation, turn serviceNativeTurn, cmd *serviceCommand, in serviceActionInput, actionID string, apply bool) error {
	var err error
	if apply {
		// The native inbox returns a previous command before checking pending state.
		// Retrying its stable key is safe after a lost response; a new stale answer is rejected.
		if err = s.nativeActionOnTurn(ctx, ep, inv, turn, cmd, in, actionID, false); err != nil && !errors.Is(err, errNativeActionNotPending) {
			return err
		}
		var answer map[string]any
		if err = json.Unmarshal(in.Payload, &answer); err != nil || answer == nil {
			return fmt.Errorf("native action payload must be an object")
		}
		return s.applyNativeServiceInput(ctx, ep, inv, turn, cmd, "reply", actionID, answer)
	}
	snapshot, err := s.nativeServiceSnapshot(ctx, inv, turn)
	if err != nil {
		return err
	}
	projection, _ := snapshot["projection"].(map[string]any)
	interactions, _ := projection["interactions"].(map[string]any)
	for _, value := range interactions {
		data, _ := value.(map[string]any)
		if data["runId"] != turn.ID || data["id"] != actionID || data["status"] != "pending" || data["automatic"] == true {
			continue
		}
		if data["kind"] != "confirmation" {
			continue
		}
		if !s.nativeConfirmationAllowed(ctx, ep, inv, turn.Owner, cmd.Principal, data) {
			return fmt.Errorf("tool confirmation requires a designated human or explicitly delegated approver")
		}
		return nil
	}
	return errNativeActionNotPending
}

func (s *Server) projectNativeServiceEvents(ctx context.Context, ep *model.Endpoint, inv *model.EndpointInvocation, j serviceapi.Journal, turn serviceNativeTurn) error {
	return s.projectNativeRuntimeEvents(ctx, ep.Tenant, j, turn, inv.ID.String(), ep.TargetRef.String(), inv.ID.String(), "native:")
}

// Each original Attempt has an independent durable cursor and public identity.
func (s *Server) projectNativeRuntimeEvents(ctx context.Context, tenant string, j serviceapi.Journal, turn serviceNativeTurn, executionID, agentID, cursorKey, actionPrefix string) error {
	cursor := ""
	path := "service-api/native-cursors"
	if item, err := s.store.KV().Get(ctx, tenant, path, cursorKey); err == nil {
		if err = json.Unmarshal(item.Value, &cursor); err != nil {
			return err
		}
	} else if err != store.ErrNotFound {
		return err
	}
	for {
		raw, err := s.nativeRuntimeRequest(ctx, turn, product.ManagedRuntimeCall{Operation: "events", Limit: 100, After: cursor})
		if err != nil {
			return err
		}
		var page durableEventPage
		if err = json.Unmarshal(raw, &page); err != nil {
			return err
		}
		for _, event := range page.Events {
			kind, projected := durableProgress(event)
			if event.RunID != turn.ID || kind == "" {
				continue
			}
			data := map[string]any{"execution_id": executionID, "agent_id": agentID}
			for k, v := range projected {
				switch k {
				case "source", "run_id", "turn_id", "execution_id", "agent_id":
					continue
				}
				data[k] = v
			}
			if id, ok := data["item_id"].(string); ok {
				data["item_id"] = executionID + ":" + id
			}
			if strings.HasPrefix(kind, "required_action.") {
				if id, ok := data["request_id"].(string); ok {
					data["request_id"] = actionPrefix + id
				}
			}
			if _, err = j.Append(ctx, "native:"+turn.Context.SessionID+":"+event.EventID, kind, data); err != nil {
				return err
			}
		}
		if page.Cursor == "" || page.more() && page.Cursor == cursor {
			return fmt.Errorf("managed event cursor did not advance")
		}
		cursor = page.Cursor
		raw, _ = json.Marshal(cursor)
		if _, err = s.store.KV().Put(ctx, tenant, path, cursorKey, raw); err != nil {
			return err
		}
		if !page.more() {
			return nil
		}
	}
}

func (s *Server) nativeConfirmationAllowed(ctx context.Context, ep *model.Endpoint, inv *model.EndpointInvocation, owner, principal string, request map[string]any) bool {
	if s.localDev {
		return true
	}
	if !strings.HasPrefix(principal, "platform-user:") {
		return false
	}
	user := strings.TrimPrefix(principal, "platform-user:")
	if designated, ok := request["approver_ref"].(string); ok && designated != "" {
		return designated == user || designated == principal
	}
	if user == owner {
		return true
	}
	if inv.ApplicationID == nil {
		return false
	}
	app, err := s.store.Applications().Get(ctx, *inv.ApplicationID)
	// Only the Managed Agent owner can delegate confirmation through an Application they own.
	return err == nil && app.Status == "active" && app.Tenant == ep.Tenant && app.Namespace == ep.Namespace && app.OwnerUserID == owner && app.Allows(user, "approve")
}
