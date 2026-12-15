// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
package product

import (
	"bytes"
	"encoding/json"
	"github.com/gin-gonic/gin"
	"net/http/httptest"
	"testing"
)

func TestDurableMemoryReceiptsAndCancellation(t *testing.T) {
	s := resourceTestServer(t)
	s.cfg.InternalToken = "durable-memory-fixture-token"
	owner, store, env := shortID("owner_"), shortID("store_"), shortID("env_")
	resourceSQL(t, s, `INSERT INTO memory_stores(store_id,owner_id,name,created_at,updated_at) VALUES($1,$2,'notes',1,1)`, store, owner)
	resourceSQL(t, s, `INSERT INTO environments(environment_id,owner_id,name,type,created_at,updated_at) VALUES($1,$2,'env','cloud',1,1)`, env, owner)
	router := gin.New()
	router.Use(s.Middlewares()...)
	s.registerInternal(router)
	call := func(action, id, op, content string, version int, caller string) (int, map[string]any) {
		t.Helper()
		body := mustJSON(gin.H{"action": action, "session": "scope", "executionId": id, "arguments": gin.H{"storeId": store, "operation": op, "path": "note.md", "content": content, "expectedVersion": version}})
		req := httptest.NewRequest("POST", "/api/internal/durable-memory", bytes.NewBufferString(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-Managed-Agents-Internal-Token", s.cfg.InternalToken)
		req.Header.Set("X-Managed-Agents-Internal-User", caller)
		req.Header.Set("X-Managed-Agents-Internal-Environment", env)
		out := httptest.NewRecorder()
		router.ServeHTTP(out, req)
		var result map[string]any
		if err := json.Unmarshal(out.Body.Bytes(), &result); err != nil {
			t.Fatal(out.Code, out.Body.String())
		}
		return out.Code, result
	}
	expect := func(action, id, op, content string, version int, state string) map[string]any {
		t.Helper()
		code, r := call(action, id, op, content, version, owner)
		if code != 200 || r["state"] != state {
			t.Fatalf("%s %s: %d %#v", action, id, code, r)
		}
		return r
	}
	if code, _ := call("start", "denied", "put", "v1", 0, "other"); code != 404 {
		t.Fatal(code)
	}
	expect("query", "write1", "put", "v1", 0, "NOT_FOUND")
	expect("start", "write1", "put", "v1", 0, "SUCCEEDED")
	read := expect("start", "read1", "get", "", 0, "SUCCEEDED")
	expect("start", "write2", "put", "v2", 1, "SUCCEEDED")
	expect("start", "write1", "put", "v1", 0, "SUCCEEDED")
	if code, _ := call("start", "write1", "put", "different", 0, owner); code != 409 {
		t.Fatal(code)
	}
	replay := expect("start", "read1", "get", "", 0, "SUCCEEDED")
	if mustJSON(read) != mustJSON(replay) {
		t.Fatal("read replay changed")
	}
	expect("start", "stale", "put", "bad", 1, "FAILED")
	expect("cancel", "cancelled", "put", "bad", 2, "CANCELLED")
	expect("start", "cancelled", "put", "bad", 2, "CANCELLED")
	current := expect("start", "read2", "get", "", 0, "SUCCEEDED")["result"].(map[string]any)
	if current["content"] != "v2" || current["version"] != float64(2) {
		t.Fatal(current)
	}
	resourceSQL(t, s, `UPDATE environments SET config_json=$1 WHERE environment_id=$2`, mustJSON(gin.H{"memoryAccess": gin.H{store: "read_only"}}), env)
	if code, _ := call("start", "readonly", "put", "bad", 2, owner); code != 403 {
		t.Fatal(code)
	}
	expect("query", "write2", "put", "v2", 1, "SUCCEEDED")
	expect("start", "search", "search", "", 0, "SUCCEEDED")
	resourceSQL(t, s, `UPDATE environments SET config_json='{}' WHERE environment_id=$1`, env)
	expect("start", "delete", "delete", "", 2, "SUCCEEDED")
	expect("start", "delete", "delete", "", 2, "SUCCEEDED")
	absent := expect("start", "absent", "get", "", 0, "SUCCEEDED")["result"].(map[string]any)
	if absent["found"] != false {
		t.Fatal(absent)
	}
}

func TestPrivateProfileIsRestrictedToItsOwnerAndPersonalAgent(t *testing.T) {
	s := resourceTestServer(t)
	owner := "test-owner"
	id, _ := personalIDs(owner, "primary")
	resourceSQL(t, s, `INSERT INTO memory_stores(store_id,owner_id,name,created_at,updated_at) VALUES($1,$2,'personal',1,1)`, id, owner)
	resourceSQL(t, s, `INSERT INTO memories(memory_id,store_id,path,content,head_version,created_at,updated_at) VALUES('profile',$1,'profile.md','prefer blue',1,1,1)`, id)
	view := gin.H{"memoryMounts": []gin.H{{"storeId": id}}, "agentSnapshot": map[string]any{"system": "instructions"}}
	for _, test := range []struct {
		owner, agent string
		private      bool
	}{{"other", "primary", true}, {owner, "different", true}, {owner, "primary", false}} {
		if err := s.ApplyPersonalProfile(t.Context(), test.owner, test.agent, test.private, view); err == nil {
			t.Fatal("private profile escaped its session boundary")
		}
	}
	if view["personalProfileVersion"] != nil || view["agentSnapshot"].(map[string]any)["system"] != "instructions" {
		t.Fatal("rejected request changed the snapshot")
	}
	if err := s.ApplyPersonalProfile(t.Context(), owner, "primary", true, view); err != nil || view["personalProfileVersion"] != 1 {
		t.Fatalf("profile missing: %v", err)
	}
	for _, op := range []string{"put", "delete"} {
		_, failure, err := applyDurableMemory(t.Context(), nil, durableMemoryArgs{StoreID: id, Path: personalProfilePath, Operation: op})
		if err != nil || failure == "" {
			t.Fatalf("profile operation %s must return a terminal failure", op)
		}
	}
}
