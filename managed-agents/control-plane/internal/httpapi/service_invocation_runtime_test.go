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
	"time"

	model "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/controlplane/model"
	serviceapi "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/invocation"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/sessionapi"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
	"github.com/google/uuid"
)

func TestNativeRuntimeRetainsHumanAndApplicationCredentialActor(t *testing.T) {
	st, err := store.Open(t.Context(), store.Config{Driver: store.DriverMemory})
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	s := NewServer(ServerOptions{Store: st})
	app := uuid.New()
	ep := &model.Endpoint{ID: uuid.New(), Tenant: "tenant", Namespace: "namespace"}
	inv := &model.EndpointInvocation{ApplicationID: &app}
	human := model.Actor{Type: model.ActorHuman, Ref: "alice"}
	actor, err := s.nativeRuntimeActor(t.Context(), ep, inv, "resource-owner", human)
	if err != nil || actor["user"] != "alice" || actor["key_hash"] != "" || actor["internal"] != false {
		t.Fatalf("human replaced: %v %v", actor, err)
	}
	key := sessionCredential{ID: uuid.New(), ApplicationID: app, Hash: "original-credential-hash", Status: "active"}
	credential := model.Actor{Type: model.ActorAutomation, Ref: "session-key:" + key.ID.String()}
	write := func() {
		raw, _ := json.Marshal(key)
		if _, err := st.KV().Put(t.Context(), ep.Tenant, applicationCredentialPath(app), key.ID.String(), raw); err != nil {
			t.Fatal(err)
		}
	}
	write()
	actor, err = s.nativeRuntimeActor(t.Context(), ep, inv, "resource-owner", credential)
	if err != nil || actor["key_hash"] != key.Hash || actor["credential_ref"] != credential.Ref || actor["internal"] != false {
		t.Fatalf("key replaced: %v %v", actor, err)
	}
	for _, mutate := range []func(){func() { key.ApplicationID = uuid.New() }, func() { key.ApplicationID = app; key.Status = "revoked" }, func() { key.Status = "active"; past := time.Now().Add(-time.Minute); key.ExpiresAt = &past }} {
		mutate()
		write()
		if _, err = s.nativeRuntimeActor(t.Context(), ep, inv, "resource-owner", credential); err == nil {
			t.Fatal("invalid original credential accepted")
		}
	}
	if _, err = s.nativeRuntimeActor(t.Context(), ep, inv, "resource-owner", model.Actor{Type: model.ActorSystem, Ref: "resource-owner"}); err == nil {
		t.Fatal("system identity replaced the original actor")
	}
}

func TestNativeInputReceiptDoesNotClaimAppliedAtAdmission(t *testing.T) {
	command := &serviceCommand{Status: "accepted"}
	for _, value := range []struct{ status, delivery, command string }{{"accepted", "pending", "submitted"}, {"accepted", "delivered", "submitted"}, {"applied", "delivered", "completed"}} {
		raw, _ := json.Marshal(map[string]any{"requestId": "input", "runId": "turn", "status": value.status, "deliveryStatus": value.delivery})
		if err := updateNativeCommandReceipt(command, "turn", raw); err != nil || command.Status != value.command || command.InputStatus != value.status || command.InputDeliveryStatus != value.delivery {
			t.Fatalf("receipt changed meaning: %+v %v", command, err)
		}
	}
	before := *command
	for _, raw := range []string{`{"requestId":"input","runId":"other","status":"applied"}`, `{"requestId":"other","runId":"turn","status":"applied"}`, `{"requestId":"input","runId":"turn","status":"unknown"}`} {
		if err := updateNativeCommandReceipt(command, "turn", json.RawMessage(raw)); err == nil || command.Status != before.Status || command.InputID != before.InputID {
			t.Fatal("invalid receipt mutated command")
		}
	}
	if err := updateNativeCommandReceipt(command, "turn", json.RawMessage(`{"requestId":"input","runId":"turn","status":"accepted"}`)); err == nil {
		t.Fatal("terminal receipt moved backwards")
	}
	command = &serviceCommand{Status: "submitted", InputID: "input"}
	if err := updateNativeCommandReceipt(command, "turn", json.RawMessage(`{"requestId":"input","runId":"turn","status":"rejected","reason":"turn_terminal"}`)); err != nil || command.Status != "failed" || command.Error != "turn_terminal" {
		t.Fatalf("rejection lost: %+v %v", command, err)
	}
}

func TestNativeEndpointPolicyScopeSeparatesEndpointCredentials(t *testing.T) {
	endpoint := uuid.New()
	v := &sessionapi.Session{Tenant: "tenant", Namespace: "namespace", Target: sessionapi.Target{Type: "agent", ID: uuid.New()}, SourceEndpointID: &endpoint}
	contract := &serviceapi.Contract{Endpoint: model.Endpoint{ID: endpoint}}
	first, err := managedRuntimePolicyScope(v, contract)
	if err != nil {
		t.Fatal(err)
	}
	other := uuid.New()
	v.SourceEndpointID = &other
	second, err := managedRuntimePolicyScope(v, contract)
	if err != nil || first == second {
		t.Fatalf("Endpoint credential policies shared: %s %s %v", first, second, err)
	}
}
