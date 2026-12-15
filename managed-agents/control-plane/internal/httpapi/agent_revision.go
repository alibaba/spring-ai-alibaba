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
	"fmt"
	model "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/controlplane/model"
	serviceapi "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/invocation"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/product"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/sessionapi"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"strconv"
)

// The signed release notification carries only identity and version. Resource
// material (including discovery credentials) travels over the internal API.
func (s *Server) publishedAgentRevision(c *gin.Context) {
	var in struct {
		Owner                   string
		Agent                   uuid.UUID
		Version                 int
		Collaborative, Teamwork bool
	}
	if s.product == nil || c.ShouldBindJSON(&in) != nil || in.Version < 1 || in.Owner == "" {
		c.Status(400)
		return
	}
	agent, err := s.store.AgentCatalog().GetAgent(c, in.Agent)
	if err != nil {
		s.writeControlPlaneError(c, err)
		return
	}
	if agent.OwnerRef != in.Owner {
		c.Status(403)
		return
	}
	ns, err := s.store.Access().GetNamespace(c, agent.Tenant, agent.Namespace)
	if err != nil {
		s.writeControlPlaneError(c, err)
		return
	}
	c.Set(ctxNamespaceAccess, &namespaceAccess{User: in.Owner, Namespace: ns, Roles: ns.Roles(in.Owner)})
	req := sessionOptions{Target: sessionapi.Target{Type: "agent", ID: in.Agent, Version: in.Version}, Collaborative: in.Collaborative, Teamwork: in.Teamwork}
	ep, err := s.sessionTargetConfiguration(c, agent.Tenant, agent.Namespace, req.Target)
	if err == nil {
		err = s.sendAgentRevision(c, ep, req, "platform-user:"+in.Owner, nil)
	}
	if err != nil {
		s.writeControlPlaneError(c, err)
	}
}

func (s *Server) sendAgentRevision(c *gin.Context, ep *model.Endpoint, req sessionOptions, principal string, app *uuid.UUID) error {
	ep.ID = req.Target.ID
	contract, err := s.bindAgentResources(c, c.Request.Context(), ep, &req, principal, uuid.Nil)
	if err != nil || contract == nil {
		return err
	}
	if !s.publicSessionIsManaged(contract) {
		c.JSON(400, ErrorResponse{Error: "Managed Agent required"})
		return nil
	}
	// Reuse the contract resolver with an unpersisted resource scope. Never call sessionapi.Save.
	resource := &sessionapi.Session{Tenant: ep.Tenant, Namespace: ep.Namespace, Principal: principal, ApplicationID: app, Target: req.Target, RuntimeOwner: "dataplane", Status: "active"}
	resource.Contract, err = json.Marshal(contract)
	if err != nil {
		return err
	}
	out, err := s.projectRuntime(c.Request.Context(), resource, contract, true)
	if err != nil {
		return err
	}
	policy := out["policy"].(gin.H)
	policy["revision_policy"] = true
	if app != nil {
		policy["credential_owner"] = c.GetString("userId")
	}
	out["principal"] = principal
	var files struct {
		Files       map[string]string `json:"files"`
		Definitions map[string]string `json:"definitionFiles"`
	}
	if json.Unmarshal(contract.Definitions[req.Target.ID.String()], &files) == nil {
		out["teamManifest"] = files.Files["team.json"] != "" || files.Definitions["team.json"] != ""
	}
	out["personal"] = accessFrom(c) != nil && accessFrom(c).Namespace.Kind == "personal" && accessFrom(c).Namespace.Owner == accessFrom(c).User
	view := out["view"].(map[string]any)
	for _, key := range []string{"id", "createdAt", "updatedAt", "runtimeStatus", "status"} {
		delete(view, key)
	}
	appID := ""
	if app != nil {
		appID = app.String()
	}
	// Keep only the frozen dependencies needed to re-evaluate grants. Exclude user
	// input, inline resource contents and the resolved credentials.
	var options map[string]json.RawMessage
	if err = json.Unmarshal(contract.SessionOptions, &options); err != nil {
		return err
	}
	for _, key := range []string{"resources", "metadata", "title"} {
		delete(options, key)
	}
	contract.SessionOptions, err = json.Marshal(options)
	if err != nil {
		return err
	}
	resource.Contract, err = json.Marshal(contract)
	if err != nil {
		return err
	}
	descriptor, err := json.Marshal(gin.H{"principal": principal, "tenant": ep.Tenant, "namespace": ep.Namespace, "target": req.Target, "applicationId": app, "contract": resource.Contract})
	if err != nil {
		return err
	}
	err = s.product.TrackPolicy(c, product.PolicyTarget{Scope: policy["scope_id"].(string), Tenant: ep.Tenant, Namespace: ep.Namespace, Application: appID, Resource: descriptor})
	if err != nil {
		return err
	}
	c.JSON(200, out)
	return nil
}

func (s *Server) resourcePolicy(ctx context.Context, t product.PolicyTarget) (gin.H, error) {
	if len(t.Resource) == 0 {
		return s.readRuntimeProjection(ctx, t.Tenant, t.Session, false)
	}
	var resource sessionapi.Session
	if err := json.Unmarshal(t.Resource, &resource); err != nil {
		return nil, err
	}
	if resource.ID != uuid.Nil || resource.Tenant != t.Tenant || resource.Namespace != t.Namespace {
		return nil, fmt.Errorf("resource scope mismatch")
	}
	resource.Status = "active"
	resource.RuntimeOwner = "dataplane"
	contract, err := serviceapi.ReadContract(resource.Contract)
	if err != nil {
		return nil, err
	}
	out, err := s.projectRuntime(ctx, &resource, contract, false)
	if err != nil {
		return nil, err
	}
	policy := out["policy"].(gin.H)
	if policy["scope_id"] != t.Scope {
		return nil, fmt.Errorf("revision policy scope mismatch")
	}
	policy["revision_policy"] = true
	if app, ok := policy["application"].(*model.Application); ok {
		policy["credential_owner"] = app.OwnerUserID
	}
	return out, nil
}

func (s *Server) revisionPolicy(c *gin.Context) {
	t, err := s.product.RevisionTarget(c, c.Param("scope"))
	if err != nil {
		s.writeControlPlaneError(c, err)
		return
	}
	out, err := s.resourcePolicy(c, t)
	if err != nil {
		s.writeControlPlaneError(c, err)
		return
	}
	c.JSON(200, out["policy"])
}

func (s *Server) managedSessionIndex(c *gin.Context) {
	agent, ok := parseUUIDParam(c, "agentId")
	if !ok {
		return
	}
	a := accessFrom(c)
	if a == nil || a.Namespace == nil || s.product == nil || !a.Namespace.Decide(a.User, "agent:"+agent.String(), "use").Allowed {
		c.Status(403)
		return
	}
	rows, err := s.product.SessionIndex(c, a.Namespace.Tenant, a.Namespace.Name, agent.String(), "platform-user:"+a.User, max(1, min(100, queryInt(c, "limit", 50))), max(0, queryInt(c, "offset", 0)))
	if err != nil {
		s.writeControlPlaneError(c, err)
		return
	}
	c.JSON(200, gin.H{"data": rows})
}

func (s *Server) publishedAgentHeads(c *gin.Context) {
	after, err := strconv.ParseInt(c.DefaultQuery("after", "0"), 10, 64)
	if err != nil || after < 0 || s.product == nil {
		c.Status(400)
		return
	}
	heads, err := s.product.PublishedAgents(c, after)
	if err != nil {
		s.writeControlPlaneError(c, err)
		return
	}
	c.JSON(200, heads)
}
