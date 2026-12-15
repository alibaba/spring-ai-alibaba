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
	"log/slog"
	"time"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/policychanges"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/product"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
	"github.com/gin-gonic/gin"
)

func (s *Server) SchedulePolicies(ctx context.Context, changes []policychanges.Change) error {
	return s.product.SchedulePolicies(ctx, changes)
}

// One signed delta per distinct permission scope, not one HTTP request per Turn.
// Rebuild from the authoritative resources, never from an earlier delivery.
func (s *Server) PushPolicies(ctx context.Context, send func([]policychanges.Change) error) error {
	targets, err := s.product.DuePolicies(ctx)
	if err != nil {
		return err
	}
	for _, target := range targets {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if err := s.pushPolicy(ctx, target, send); err != nil {
			slog.Warn("scope projection pending", "scope", target.Scope, "error", err)
		}
	}
	return nil
}

func (s *Server) pushPolicy(ctx context.Context, t product.PolicyTarget, send func([]policychanges.Change) error) error {
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	issued := time.Now()
	snapshot, err := s.resourcePolicy(ctx, t)
	if err != nil && !errors.Is(err, store.ErrNotFound) {
		return err
	}
	fact := gin.H{"kind": "policy", "scope_id": t.Scope, "tenant": t.Tenant, "namespace": t.Namespace,
		"issued_at": issued.UnixMicro(), "enabled": false, "valid_until": issued.Add(time.Hour).UnixMilli()}
	renew := false
	if err == nil {
		policy := snapshot["policy"].(gin.H)
		if policy["scope_id"] == t.Scope && policy["enabled"] == true {
			renew = true
			// Exclude application definitions, mounted resources and runtime configuration.
			for _, k := range []string{"humans", "credentials", "enabled", "issued_at", "valid_until", "execution_until"} {
				fact[k] = policy[k]
			}
		}
	}
	payload, err := json.Marshal(fact)
	if err != nil {
		return err
	}
	if err = send([]policychanges.Change{{Tenant: t.Tenant, Namespace: t.Namespace, Payload: payload, CreatedAt: issued}}); err != nil {
		return err
	}
	return s.product.DeliveredPolicy(ctx, t, renew)
}
