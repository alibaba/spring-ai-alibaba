// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.

package product

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
)

func TestPersonalDevicesRequireAuthenticationEnabled(t *testing.T) {
	s := &Server{}
	s.cfg.LocalDev = true
	router := gin.New()
	s.registerDevices(router)
	router.POST("/api/user/device-hands", s.DeviceHands)
	for path, code := range map[string]int{"/api/user/devices": 404, "/api/internal/durable-device": 404, "/api/user/device-hands": 401} {
		out := httptest.NewRecorder()
		req := httptest.NewRequest("POST", path, nil)
		req.Header.Set("Authorization", "Bearer hands_example")
		router.ServeHTTP(out, req)
		if out.Code != code {
			t.Fatalf("unexpected device access on %s: %d", path, out.Code)
		}
	}
}

func TestPersonalDeviceReadOwnershipLeaseAndReceipt(t *testing.T) {
	s := resourceTestServer(t)
	owner := "folder-owner"
	resourceSQL(t, s, `INSERT INTO users(user_id,username,password_hash,created_at) VALUES($1,$1,'unused',0)`, owner)
	router := gin.New()
	router.POST("/api/user/device-hands", s.DeviceHands)
	group := router.Group("")
	group.Use(func(c *gin.Context) { c.Set(ctxUserID, c.GetHeader("X-Managed-Agents-Internal-User")) })
	s.registerDevices(group)
	call := func(user, method, path, token string, in gin.H, code int) gin.H {
		t.Helper()
		req := httptest.NewRequest(method, path, bytes.NewBufferString(mustJSON(in)))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("X-Managed-Agents-Internal-User", user)
		out := httptest.NewRecorder()
		router.ServeHTTP(out, req)
		if out.Code != code {
			t.Fatalf("%s returned %d, expected %d", path, out.Code, code)
		}
		var result gin.H
		if code != 204 && json.Unmarshal(out.Body.Bytes(), &result) != nil {
			t.Fatal("expected JSON object")
		}
		return result
	}
	device := call(owner, "POST", "/api/user/devices", "", gin.H{"name": "laptop"}, 201)
	id, token := device["id"].(string), device["token"].(string)
	rpc := func(body gin.H, status int) gin.H {
		return call("", "POST", "/api/user/device-hands", token, body, status)
	}
	dispatch := func(action, key, state string) gin.H {
		t.Helper()
		r := call(owner, "POST", "/api/internal/durable-device", "", gin.H{"deviceId": id, "executionId": key, "sessionId": "session", "turnId": "turn", "path": "note.txt", "action": action}, 200)
		if r["state"] != state {
			t.Fatalf("expected %s for %s, got %v", state, key, r)
		}
		return r
	}
	call("other", "DELETE", "/api/user/devices/"+id, "", nil, 404)
	call("", "POST", "/api/user/device-hands", "account-token", gin.H{"action": "claim"}, 401)
	dispatch("query", "a", "NOT_FOUND")
	dispatch("start", "a", "RUNNING")
	dispatch("start", "a", "RUNNING")
	claim := func() gin.H {
		row := rpc(gin.H{"action": "claim"}, 200)["job"].(map[string]any)
		return gin.H{"jobId": row["jobId"], "lease": row["lease"], "action": "finish", "content": "accepted"}
	}
	first := claim()
	if rpc(gin.H{"action": "claim"}, 200)["job"] != nil {
		t.Fatal("concurrent lease granted")
	}
	rpc(gin.H{"action": "renew", "jobId": first["jobId"], "lease": first["lease"]}, 200)
	resourceSQL(t, s, `UPDATE device_reads SET expires=0 WHERE job_id=$1`, first["jobId"])
	next := claim()
	if next["lease"] == first["lease"] || next["jobId"] != first["jobId"] {
		t.Fatal("expected a new lease for same job")
	}
	rpc(first, 409)
	next["content"] = strings.Repeat("x", 65537)
	rpc(next, 400)
	next["content"] = "binary\x00"
	rpc(next, 400)
	next["content"] = "accepted"
	rpc(next, 200)
	rpc(next, 200)
	next["content"] = "changed"
	rpc(next, 409)
	if dispatch("query", "a", "SUCCEEDED")["result"].(map[string]any)["content"] != "accepted" {
		t.Fatal("receipt changed")
	}
	dispatch("cancel", "a", "SUCCEEDED")
	dispatch("cancel", "before-start", "CANCELLED")
	dispatch("start", "before-start", "CANCELLED")
	dispatch("start", "b", "RUNNING")
	b := claim()
	dispatch("cancel", "b", "CANCELLED")
	rpc(b, 409)
	dispatch("start", "b", "CANCELLED")
	dispatch("start", "c", "RUNNING")
	c := claim()
	call(owner, "DELETE", "/api/user/devices/"+id, "", nil, 204)
	rpc(c, 401)
	dispatch("query", "c", "DENIED")
	dispatch("start", "d", "DENIED")
	dispatch("query", "a", "SUCCEEDED")
}
