// Copyright 2024-2026 the original author or authors. Apache-2.0.
package product

import (
	"encoding/json"
	"github.com/gin-gonic/gin"
	"strings"
	"testing"
)

func TestWorkspaceChildrenFreezeTheirDefinitionWithoutRecursion(t *testing.T) {
	root := gin.H{"session": gin.H{"id": "session", "agentOverridesJson": "root overrides"}, "agentSnapshot": gin.H{"name": "parent", "model": "parent-model"}, "definitionFiles": map[string]string{
		"AGENTS.md": "instructions", "subagents/review.md": "---\ndescription: Review code\nmodel: review-model\nmaxIters: 4\ntools: [read_file]\nworkspace:\n  mode: shared\n---\nReview carefully.\n",
	}}
	if err := freezeManagedWorkspaceChildren(root); err != nil {
		t.Fatal(err)
	}
	children := root["childAgents"].(map[string]any)
	child := children["review"].(map[string]any)
	spec := child["agentSnapshot"].(map[string]any)
	if spec["model"] != "review-model" || spec["system"] != "Review carefully." || child["workspaceMode"] != "shared" {
		t.Fatal(child)
	}
	if len(child["definitionFiles"].(map[string]any)) != 1 || child["session"].(map[string]any)["agentOverridesJson"] != nil {
		t.Fatal("root state or child recursion leaked")
	}
	if root["agentSnapshot"].(gin.H)["model"] != "parent-model" {
		t.Fatal("root mutated")
	}
	root["definitionFiles"] = map[string]string{"subagents/../escape.md": "---\ndescription: bad\n---\nbad"}
	if err := freezeManagedWorkspaceChildren(root); err == nil {
		t.Fatal("path traversal accepted")
	}
}

func TestTeamManifestUsesOnlyPublishedRolesAndKnowledge(t *testing.T) {
	root := gin.H{"session": gin.H{"id": "id"}, "agentSnapshot": gin.H{"model": "fixture"}}
	freeze := func(body string) error {
		data, _ := json.Marshal(gin.H{"files": gin.H{"team.json": body, "AGENTS.md": "private-system", "subagents/private.md": "private-tool"}})
		return FreezeTeamManifest(root, data)
	}
	for _, invalid := range []string{`{}`, `{"roles":{"../bad":{"instructions":"x"}}}`, `{"roles":{"a":{"instructions":"x","tools":["execute"]}}}`, `{"maxParallel":10,"roles":{"a":{"instructions":"x"}}}`, `{"roles":{"a":{"instructions":"x"}},"reviewSeconds":5,"approvalSeconds":3}`} {
		if freeze(invalid) == nil {
			t.Fatal("invalid manifest accepted", invalid)
		}
	}
	if err := freeze(`{"knowledge":"public-blue","roles":{"research":{"instructions":"read"},"review":{"instructions":"check","createIssue":true}}}`); err != nil {
		t.Fatal(err)
	}
	data, _ := json.Marshal(root)
	if strings.Contains(string(data), "private-") {
		t.Fatal("unexpected private resource")
	}
	children := root["childAgents"].(map[string]any)
	if len(children) != 2 {
		t.Fatal(children)
	}
	for role, config := range children {
		child := config.(map[string]any)
		if !strings.Contains(child["agentSnapshot"].(map[string]any)["system"].(string), "public-blue") {
			t.Fatal(role)
		}
		tools := child["toolNames"].([]string)
		if role == "review" && (len(tools) != 1 || tools[0] != "team_create_issue") || role == "research" && len(tools) != 0 {
			t.Fatal(role, tools)
		}
	}
}
