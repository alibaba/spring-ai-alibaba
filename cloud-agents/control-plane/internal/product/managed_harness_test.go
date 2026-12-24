// Copyright 2024-2026 the original author or authors.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.

package product

import (
	"errors"
	"testing"
)

func TestPinHarness(t *testing.T) {
	for _, in := range []ManagedEngine{{}, {Harness: "pi"}, {Harness: "pi", HarnessVersion: "1.10.0"}} {
		if err := in.ValidateEngine(); err != nil {
			t.Fatal(err)
		}
	}
	for _, in := range []ManagedEngine{{Harness: "typescript"}, {Harness: "codex"}, {Harness: "spring-ai"}, {Harness: "custom-command"}, {HarnessVersion: "latest"}} {
		if in.ValidateEngine() == nil {
			t.Fatalf("accepted engine override: %+v", in)
		}
	}
	s := map[string]any{"definitionDigest": "same", "harness": "typescript"}
	pinHarness(s)
	if s["harness"] != "pi" || s["harnessVersion"] != "1.10.0" {
		t.Fatal("engine pin lost")
	}
	expected := contentDigest(map[string]any{"definition": "same", "harness": "pi", "harnessVersion": "1.10.0"})
	if s["definitionDigest"] != expected {
		t.Fatal("revision digest did not include engine version")
	}
}

func TestManagedPiPublicationAndLegacyRepublish(t *testing.T) {
	s := resourceTestServer(t)
	s.cfg.WorkspaceRoot = t.TempDir()
	ctx := t.Context()
	input := ManagedDefinitionInput{Name: "Review", Model: "route-a"}
	input.Harness = "codex"
	if _, err := s.EnsureManagedDefinition(ctx, "owner", "review", input); err == nil {
		t.Fatal("non-Pi publication accepted")
	}
	if _, err := s.ManagedDefinition(ctx, "owner", "review"); !errors.Is(err, ErrManagedDefinitionNotFound) {
		t.Fatalf("rejected definition persisted: %v", err)
	}
	input.Harness = ""
	created, err := s.EnsureManagedDefinition(ctx, "owner", "review", input)
	if err != nil {
		t.Fatal(err)
	}
	if created["harness"] != managedHarness || created["harnessVersion"] != managedHarnessVersion || created["definitionDigest"] == nil {
		t.Fatal("missing managed engine on original definition")
	}
	if _, err := s.RuntimeDefinitionVersion(ctx, "another-owner", "review", 1); err == nil {
		t.Fatal("cross-owner version disclosure")
	}
	if _, err := s.UpdateManagedDefinition(ctx, "another-owner", "review", input, 1); !errors.Is(err, ErrManagedDefinitionNotFound) {
		t.Fatalf("cross-owner publication: %v", err)
	}
	input.HarnessVersion = "latest"
	if _, err := s.UpdateManagedDefinition(ctx, "owner", "review", input, 1); err == nil {
		t.Fatal("unverified Pi release accepted")
	}
	input.HarnessVersion = ""
	input.Model = "route-b"
	changingModel, err := s.UpdateManagedDefinition(ctx, "owner", "review", input, 1)
	if err != nil || changingModel["definitionDigest"] == created["definitionDigest"] {
		t.Fatalf("model change must produce a new digest: %v", err)
	}
	if _, err := s.UpdateManagedDefinition(ctx, "owner", "review", input, 1); !errors.Is(err, ErrManagedDefinitionConflict) {
		t.Fatalf("stale version overwrote current release: %v", err)
	}
	// Emulate a historical release lacking an engine version. Only the new revision may change.
	legacy, err := s.definitionSnapshot(ctx, "owner", "review", 2)
	if err != nil {
		t.Fatal(err)
	}
	delete(legacy, "harnessVersion")
	legacy["harness"] = "typescript"
	legacy["definitionDigest"] = "historical"
	resourceSQL(t, s, "UPDATE agent_versions SET snapshot_json=$1 WHERE owner_id='owner' AND agent_id='review' AND version=2", mustJSON(legacy))
	republished, err := s.UpdateManagedDefinition(ctx, "owner", "review", input, 2)
	if err != nil || republished["harness"] != managedHarness || republished["harnessVersion"] != managedHarnessVersion {
		t.Fatalf("republish did not bind managed Pi: %v", err)
	}
	original, err := s.RuntimeDefinitionVersion(ctx, "owner", "review", 1)
	if err != nil || original["model"] != "route-a" || original["definitionDigest"] != created["definitionDigest"] {
		t.Fatalf("original publication changed: %v", err)
	}
	old, err := s.RuntimeDefinitionVersion(ctx, "owner", "review", 2)
	if err != nil || old["harness"] != "typescript" || old["harnessVersion"] != nil || old["definitionDigest"] != "historical" {
		t.Fatalf("legacy publication changed: %v", err)
	}
}
