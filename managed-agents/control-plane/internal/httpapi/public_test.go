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

package httpapi

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestPublicRoutingAndPrivateBoundary(t *testing.T) {
	checkRequest := func(r *http.Request) {
		for _, h := range []string{"Internal-Token", "Internal-User", "Internal-Environment", "Runtime-Token", "Environment-Key"} {
			if r.Header.Get("X-Managed-Agents-"+h) != "" {
				t.Errorf("private header reached handler: %s", h)
			}
		}
		if r.Header.Get("Authorization") != "Bearer user" {
			t.Error("user credentials lost")
		}
	}
	local := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		checkRequest(r)
		w.WriteHeader(204)
	})
	handler := publicHandler(local, false)
	for path, status := range map[string]int{
		"/": 204, "/personal": 204, "/personal.html": 204, "/api/auth/me": 204, "/api/sessions": 204, "/v1/sessions-other": 204,
		"/internal": 404, "/internal/durable/backend": 404, "/api/internal/runtime-admissions": 404, "/api%2Finternal/secret": 404,
		"/api/../internal": 404, "/api//internal": 404, "/v1/sessions/../internal": 404,
		"/api/workspaces/ws": 503, "/v1/sessions/id/artifacts": 404, "/api/files;id=x": 503,
		"/v1/sessions": 404, "/v1/sessions/id/events": 404,
	} {
		req := httptest.NewRequest("GET", path+"?cursor=12", nil)
		for _, h := range []string{"Internal-Token", "Internal-User", "Internal-Environment", "Runtime-Token", "Environment-Key"} {
			req.Header.Set("X-Managed-Agents-"+h, "untrusted")
		}
		req.Header.Set("Authorization", "Bearer user")
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, req)
		if w.Code != status {
			t.Errorf("%s returned %d want %d", path, w.Code, status)
		}
	}
}

func TestPublicBindFailureStopsPrivateServer(t *testing.T) {
	occupied, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer occupied.Close()
	s := NewServer(ServerOptions{Addr: "127.0.0.1:0", DisableExecutionWorkers: true})
	if err = s.EnablePublicHTTP(occupied.Addr().String(), true); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err = s.Start(ctx); err == nil || ctx.Err() != nil {
		t.Fatalf("expected immediate bind failure, got %v", err)
	}
}
