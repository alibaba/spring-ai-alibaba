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

package product

import (
	"encoding/json"
	"testing"
)

func TestSessionIndexMonotonicAndScoped(t *testing.T) {
	s := resourceTestServer(t)
	ctx := t.Context()
	v := SessionSummary{Tenant: "t", Namespace: "n", Agent: shortID("agent_"), ID: shortID("session_"), Principal: "platform-user:a", Version: 3, Created: 1, Updated: 2}
	write := func(n int64, status string) {
		t.Helper()
		v.Status, v.Revision = status, n
		raw, _ := json.Marshal(v)
		if err := s.ApplySessionIndex(ctx, raw); err != nil {
			t.Fatal(err)
		}
	}
	read := func(user string) []SessionSummary {
		t.Helper()
		records, err := s.SessionIndex(ctx, "t", "n", v.Agent, user, 10, 0)
		if err != nil {
			t.Fatal(err)
		}
		return records
	}
	write(2, "archived")
	write(1, "active")
	write(2, "active")
	if rows := read(v.Principal); len(rows) != 1 || rows[0].Status != "archived" || rows[0].Version != 3 {
		t.Fatalf("out-of-order Session events: %+v", rows)
	}
	if len(read("platform-user:b")) != 0 {
		t.Fatal("cross-principal leak")
	}
	write(3, "active")
	write(4, "deleted")
	write(5, "active")
	if rows := read(v.Principal); len(rows) != 1 || rows[0].Status != "deleted" || rows[0].Revision != 4 {
		t.Fatalf("tombstone lost: %+v", rows)
	}
}
