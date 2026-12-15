// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.

package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/product"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/sessionapi"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
	"github.com/google/uuid"
)

// A trigger, endpoint or AgentTask owns its external correlation ID. Its
// immutable binding and actual lifecycle live together in Agent Service.
func (s *Server) nativeBindings() bool {
	// The standalone Go development server can use a mock model backend
	// without deploying the Java Session service. An integrated deployment,
	// including a control-only replica, must route managed bindings to Java.
	return s.product != nil && s.product.UsesAgentService() && (!s.localDev || s.agentServiceRuntime || s.agentServiceClient != nil)
}

func (s *Server) stageManagedBinding(ctx context.Context, v *sessionapi.Session) error {
	if !s.nativeBindings() {
		return sessionapi.Save(ctx, s.store, v, true)
	}
	v.RuntimeOwner = "dataplane"
	_, err := s.exchangeBinding(ctx, v.Tenant, v.ID, v)
	return err
}

func (s *Server) managedBinding(ctx context.Context, tenant string, id uuid.UUID) (*sessionapi.Session, error) {
	if !s.nativeBindings() {
		return sessionapi.Get(ctx, s.store, tenant, id)
	}
	v, err := s.exchangeBinding(ctx, tenant, id, nil)
	if errors.Is(err, store.ErrNotFound) {
		// Compatibility for contracts registered before the data-plane cutover.
		return sessionapi.Get(ctx, s.store, tenant, id)
	}
	return v, err
}

func (s *Server) exchangeBinding(ctx context.Context, tenant string, id uuid.UUID, create *sessionapi.Session) (*sessionapi.Session, error) {
	raw, err := s.product.ManagedBinding(ctx, map[string]any{"context": map[string]any{"version": 1, "permissionExpiresAt": time.Now().Add(time.Minute).UnixMilli(), "tenant": tenant, "sessionId": id}, "binding": create})
	if err != nil {
		var upstream *product.ManagedServiceError
		if errors.As(err, &upstream) {
			switch upstream.StatusCode {
			case 404:
				return nil, store.ErrNotFound
			case 409:
				return nil, store.ErrConflict
			case 403:
				return nil, store.ErrForbidden
			}
		}
		return nil, err
	}
	var v sessionapi.Session
	if json.Unmarshal(raw, &v) != nil || v.ID != id || v.Tenant != tenant || v.RuntimeOwner != "dataplane" || len(v.Contract) == 0 {
		return nil, store.ErrForbidden
	}
	return &v, nil
}
