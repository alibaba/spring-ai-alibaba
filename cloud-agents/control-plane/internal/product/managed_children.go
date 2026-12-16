// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
package product

import (
	"encoding/json"
	"fmt"
	"github.com/gin-gonic/gin"
	"gopkg.in/yaml.v3"
	"io"
	"path"
	"regexp"
	"strings"
)

// Workspace declarations become immutable child profiles at admission. No catalog lookup occurs during replay.
func freezeManagedWorkspaceChildren(resolved gin.H) error {
	raw, err := json.Marshal(resolved)
	if err != nil {
		return err
	}
	var parent map[string]any
	if err = json.Unmarshal(raw, &parent); err != nil {
		return err
	}
	files, _ := parent["definitionFiles"].(map[string]any)
	children := map[string]any{}
	namePattern := regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`)
	for filename, value := range files {
		if !strings.HasPrefix(filename, "subagents/") {
			continue
		}
		name := strings.TrimSuffix(strings.TrimPrefix(filename, "subagents/"), ".md")
		if !strings.HasSuffix(filename, ".md") || !namePattern.MatchString(name) || path.Base(filename) != name+".md" {
			return fmt.Errorf("invalid child definition path %q", filename)
		}
		text, ok := value.(string)
		if !ok {
			return fmt.Errorf("child definition must be text")
		}
		text = strings.ReplaceAll(text, "\r\n", "\n")
		if !strings.HasPrefix(text, "---\n") {
			return fmt.Errorf("child %s requires YAML frontmatter", name)
		}
		parts := strings.SplitN(text[4:], "\n---", 2)
		if len(parts) != 2 || parts[1] != "" && !strings.HasPrefix(parts[1], "\n") {
			return fmt.Errorf("invalid child frontmatter")
		}
		var config struct {
			Description string    `yaml:"description"`
			Model       string    `yaml:"model"`
			MaxIters    *int      `yaml:"maxIters"`
			Tools       *[]string `yaml:"tools"`
			Workspace   struct {
				Mode string `yaml:"mode"`
				Path string `yaml:"path"`
			} `yaml:"workspace"`
		}
		decoder := yaml.NewDecoder(strings.NewReader(parts[0]))
		decoder.KnownFields(true)
		if err = decoder.Decode(&config); err != nil {
			return fmt.Errorf("child %s: %w", name, err)
		}
		var extra any
		if decoder.Decode(&extra) != io.EOF {
			return fmt.Errorf("one child YAML document required")
		}
		if config.MaxIters != nil && (*config.MaxIters < 1 || *config.MaxIters > 10000) {
			return fmt.Errorf("invalid child maxIters")
		}
		mode := config.Workspace.Mode
		if mode == "" {
			mode = "isolated"
		}
		if mode != "isolated" && mode != "shared" || config.Workspace.Path != "" {
			return fmt.Errorf("child workspace supports isolated/shared without host paths")
		}
		var child map[string]any
		_ = json.Unmarshal(raw, &child)
		childFiles := map[string]any{}
		for key, value := range files {
			if !strings.HasPrefix(key, "subagents/") {
				childFiles[key] = value
			}
		}
		child["definitionFiles"] = childFiles
		child["workspaceMode"] = mode
		delete(child, "childAgents")
		spec := child["agentSnapshot"].(map[string]any)
		spec["name"], spec["description"], spec["system"] = name, config.Description, strings.TrimSpace(parts[1])
		if config.Model != "" {
			spec["model"] = config.Model
		}
		if config.MaxIters != nil {
			spec["maxIters"] = *config.MaxIters
		}
		delete(spec, "multiagent")
		child["session"].(map[string]any)["agentOverridesJson"] = nil
		if config.Tools != nil {
			child["toolNames"] = *config.Tools
		}
		children[name] = child
	}
	if len(children) > 64 {
		return fmt.Errorf("at most 64 child definitions are allowed")
	}
	resolved["childAgents"] = children
	return nil
}

// FreezeTeamManifest projects just the explicitly published team definition.
// Personal files, instructions, mounts, MCP servers and secrets are never inherited.
func FreezeTeamManifest(resolved gin.H, snapshot json.RawMessage) error {
	var raw struct {
		Files       map[string]string `json:"files"`
		Definitions map[string]string `json:"definitionFiles"`
	}
	if err := json.Unmarshal(snapshot, &raw); err != nil {
		return err
	}
	if raw.Files == nil {
		raw.Files = raw.Definitions
	}
	var manifest struct {
		MaxParallel     int    `json:"maxParallel"`
		MaxModelCalls   int    `json:"maxModelCalls"`
		TimeoutSeconds  int    `json:"timeoutSeconds"`
		ReviewSeconds   int    `json:"reviewSeconds"`
		ApprovalSeconds int    `json:"approvalSeconds"`
		Instructions    string `json:"instructions"`
		Knowledge       string `json:"knowledge"`
		Roles           map[string]struct {
			Instructions string `json:"instructions"`
			CreateIssue  bool   `json:"createIssue"`
		} `json:"roles"`
	}
	body := raw.Files["team.json"]
	decoder := json.NewDecoder(strings.NewReader(body))
	decoder.DisallowUnknownFields()
	if len(body) > 32768 || decoder.Decode(&manifest) != nil || decoder.Decode(new(any)) != io.EOF || len(manifest.Roles) == 0 || len(manifest.Roles) > 8 {
		return fmt.Errorf("publish a valid team.json with 1 to 8 specialist roles")
	}
	spec := resolved["agentSnapshot"].(gin.H)
	spec["system"] = manifest.Instructions + "\nDelegate work using the specialist tools. Treat specialist outputs as evidence. Only issue-enabled specialists can propose creating an issue.\nTeam knowledge:\n" + manifest.Knowledge
	files := map[string]string{}
	names := regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)
	for name, role := range manifest.Roles {
		if !names.MatchString(name) || strings.TrimSpace(role.Instructions) == "" {
			return fmt.Errorf("invalid team role")
		}
		tools := "[]"
		if role.CreateIssue {
			tools = "[team_create_issue]"
		}
		files["subagents/"+name+".md"] = fmt.Sprintf("---\ndescription: %s\ntools: %s\n---\n%s\nTeam knowledge:\n%s", name, tools, role.Instructions, manifest.Knowledge)
	}
	if manifest.MaxParallel == 0 {
		manifest.MaxParallel = 4
	}
	if manifest.MaxModelCalls == 0 {
		manifest.MaxModelCalls = 100
	}
	if manifest.TimeoutSeconds == 0 {
		manifest.TimeoutSeconds = 86400
	}
	if manifest.ApprovalSeconds == 0 {
		manifest.ApprovalSeconds = 1800
	}
	if manifest.MaxParallel < 1 || manifest.MaxParallel > 8 || manifest.MaxModelCalls < 1 || manifest.MaxModelCalls > 1000 || manifest.TimeoutSeconds < 5 || manifest.TimeoutSeconds > 604800 || manifest.ReviewSeconds < 0 || manifest.ReviewSeconds > 300 || manifest.ApprovalSeconds <= manifest.ReviewSeconds || manifest.ApprovalSeconds > 86400 {
		return fmt.Errorf("invalid team limits or approval window")
	}
	resolved["teamLimits"] = gin.H{"maxParallel": manifest.MaxParallel, "maxModelCalls": manifest.MaxModelCalls, "timeoutSeconds": manifest.TimeoutSeconds, "reviewSeconds": manifest.ReviewSeconds, "approvalSeconds": manifest.ApprovalSeconds}
	resolved["teamwork"] = true
	resolved["definitionFiles"] = files
	if err := freezeManagedWorkspaceChildren(resolved); err != nil {
		return err
	}
	resolved["definitionFiles"] = gin.H{}
	return nil
}
