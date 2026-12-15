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
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"testing"
)

func TestSessionEnvelopeRejectsPolicyDomainAndTampering(t *testing.T) {
	key := "test-key"
	wire := func(domain string) []byte {
		mac := hmac.New(sha256.New, []byte(key))
		mac.Write([]byte(domain + "\n{}"))
		return []byte(hex.EncodeToString(mac.Sum(nil)) + "\n{}")
	}
	valid := wire("managed-session-v1")
	if data, err := verifySession(valid, key); err != nil || string(data) != "{}" {
		t.Fatalf("valid envelope: %v", err)
	}
	valid[65] ^= 1
	for _, body := range [][]byte{nil, valid, wire("managed-platform-v1")} {
		if _, err := verifySession(body, key); err == nil {
			t.Fatal("accepted invalid signature")
		}
	}
}
