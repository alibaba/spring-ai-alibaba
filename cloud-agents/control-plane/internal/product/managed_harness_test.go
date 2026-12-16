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

import "testing"

func TestPinHarness(t *testing.T) {
	digest := func(name string) string {
		s := map[string]any{"definitionDigest": "same"}
		if err := pinHarness(s, &name); err != nil {
			t.Fatal(err)
		}
		if name != "" && s["harness"] != name {
			t.Fatal("harness lost")
		}
		return s["definitionDigest"].(string)
	}
	if digest("pi") == digest("typescript") || digest("pi") != digest("pi") || digest("") != "same" {
		t.Fatal("incorrect revision digest")
	}
	name := "custom-command"
	if pinHarness(map[string]any{}, &name) == nil {
		t.Fatal("accepted unknown harness")
	}
}
