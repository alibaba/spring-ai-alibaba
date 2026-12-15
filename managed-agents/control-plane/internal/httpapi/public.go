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
	"encoding/json"
	"fmt"
	"net/http"
	"path"
	"strings"
	"time"
)

// EnablePublicHTTP serves management APIs and the Console behind Gateway.
// Only the private listener accepts service credentials.
func (s *Server) EnablePublicHTTP(addr string, files bool) error {
	if addr == s.httpServer.Addr {
		return fmt.Errorf("public and private listeners require different addresses")
	}
	s.publicServer = &http.Server{
		Addr: addr, Handler: publicHandler(s.router, files),
		ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 60 * time.Second,
	}
	return nil
}

func under(p, prefix string) bool {
	return p == prefix || strings.HasPrefix(p, prefix+"/")
}

func publicHandler(control http.Handler, files bool) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p := r.URL.Path
		// Check the decoded path before Gin can redirect or normalize it.
		clean := path.Clean(p)
		if under(clean, "/v1/sessions") || under(clean, "/internal") || under(clean, "/api/internal") ||
			(p != clean && p != clean+"/") {
			http.NotFound(w, r)
			return
		}
		for _, key := range []string{"X-Managed-Agents-Internal-Token", "X-Managed-Agents-Internal-User", "X-Managed-Agents-Internal-Environment", "X-Managed-Agents-Runtime-Token", "X-Managed-Agents-Environment-Key"} {
			r.Header.Del(key)
			r.Trailer.Del(key)
		}
		if !files && under(p, "/api") {
			for _, segment := range strings.Split(p, "/") {
				name, _, _ := strings.Cut(segment, ";")
				switch name {
				case "file", "files", "upload", "uploads", "artifact", "artifacts", "workspace", "workspaces", "attachments":
					publicError(w, http.StatusServiceUnavailable, "user_files_disabled", "User file features are disabled on this deployment")
					return
				}
			}
		}
		control.ServeHTTP(w, r)
	})
}

func publicError(w http.ResponseWriter, status int, code, message string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]string{"code": code, "message": message})
}
