// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
package httpapi

import (
	"encoding/json"
	"errors"
	"strings"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/collaboration"
	model "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/controlplane/model"
	serviceapi "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/invocation"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/sessionapi"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
)

// Only the internal admitted-execution endpoint can reach this provider. The
// target namespace and owner come from the root, never from the model.
func (s *Server) teamIssue(c *gin.Context) {
	var req struct{ Tenant, Owner, Actor, Approver, ExecutionID, Action, Title, Description, Scope string }
	root, err := uuid.Parse(c.Param("sessionId"))
	if s.localDev || err != nil || c.ShouldBindJSON(&req) != nil || req.ExecutionID == "" || req.Owner == "" || req.Tenant == "" {
		c.Status(400)
		return
	}
	ctx := c.Request.Context()
	var v *sessionapi.Session
	if req.Scope != "" {
		// An admitted effect carries its trusted root grant. Never consult a
		// potentially stale management index for authorization.
		target, e := s.product.RevisionTarget(ctx, req.Scope)
		if e != nil {
			s.writeControlPlaneError(c, e)
			return
		}
		if target.Tenant != req.Tenant || json.Unmarshal(target.Resource, &v) != nil || v == nil || v.ID != uuid.Nil {
			c.Status(403)
			return
		}
		v.Status = "active"
	} else {
		v, err = sessionapi.Get(ctx, s.store, req.Tenant, root)
	}
	if err != nil {
		s.writeControlPlaneError(c, err)
		return
	}
	contract, err := serviceapi.ReadContract(v.Contract)
	var options struct{ Collaborative, Teamwork bool }
	if err != nil || !s.publicSessionIsManaged(contract) || json.Unmarshal(contract.SessionOptions, &options) != nil || !options.Teamwork || !options.Collaborative || v.Principal != "platform-user:"+req.Owner {
		c.Status(403)
		return
	}
	ref := root.String() + "/" + req.ExecutionID
	id := uuid.NewSHA1(root, []byte("managed-issue/"+req.ExecutionID))
	issue, err := s.store.Collaboration().GetIssue(ctx, id)
	if errors.Is(err, store.ErrNotFound) {
		if req.Action != "start" {
			c.JSON(200, gin.H{"found": false})
			return
		}
		if v.Status != "active" || req.Actor == "" || req.Approver == "" || strings.TrimSpace(req.Title) == "" || len(req.Title) > 240 || len(req.Description) > 4096 {
			c.Status(400)
			return
		}
		issue, _, err = s.collaborationService().CreateIssue(ctx, collaboration.CreateIssueRequest{
			ID: id, Tenant: v.Tenant, Namespace: v.Namespace, Title: req.Title, Description: req.Description,
			Access: model.IssueAccess{Mode: "private"}, Creator: model.Actor{Type: model.ActorHuman, Ref: req.Owner},
			SourceType: "managed-session", SourceRef: ref,
		})
		// A racing delivery or lost acknowledgement may already have committed it.
		if err != nil {
			issue, err = s.store.Collaboration().GetIssue(ctx, id)
		}
	}
	if err != nil {
		s.writeControlPlaneError(c, err)
		return
	}
	if issue.Tenant != v.Tenant || issue.Namespace != v.Namespace || issue.SourceRef != ref || issue.SourceType != "managed-session" || issue.Creator.Ref != req.Owner {
		c.Status(409)
		return
	}
	// Dispatch acknowledges acceptance only. Confirmation always requires a lookup
	// by the original execution id, including after a lost response.
	if req.Action == "start" {
		c.JSON(202, gin.H{"accepted": true})
		return
	}
	c.JSON(200, gin.H{"found": true, "issueId": issue.ID, "sourceRef": ref})
}
