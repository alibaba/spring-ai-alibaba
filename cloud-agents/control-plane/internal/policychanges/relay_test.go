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

package policychanges

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
)

type once struct{ acked bool }

func (r *once) Claim(context.Context, time.Time, time.Duration, int) ([]Change, error) {
	return []Change{{Tenant: "t", ClaimToken: "lease-secret"}}, nil
}
func (r *once) Acknowledge(_ context.Context, _ uuid.UUID, token string) error {
	r.acked = token == "lease-secret"
	return nil
}
func TestPublishRequiresBrokerReceipt(t *testing.T) {
	r := new(once)
	fail := errors.New("offline")
	err := publish(t.Context(), r, "key", nil, func(context.Context, []byte) error { return fail })
	if !errors.Is(err, fail) || r.acked {
		t.Fatal("lost pending change")
	}
	err = publish(t.Context(), r, "key", nil, func(_ context.Context, b []byte) error {
		if strings.IndexByte(string(b), '\n') != 64 || strings.Contains(string(b), "lease-secret") || !strings.Contains(string(b), `"tenant":"t"`) {
			t.Fatal("invalid envelope")
		}
		return nil
	})
	if err != nil || !r.acked {
		t.Fatal("missing acknowledgement", err)
	}
}
