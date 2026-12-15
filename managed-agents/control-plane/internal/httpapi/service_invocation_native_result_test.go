/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package httpapi

import "testing"

func TestNativeServiceTurnAnswerUsesCanonicalRoleAndFinalOutput(t *testing.T) {
	for _, final := range []string{"complete reply", ""} {
		snapshot := map[string]any{
			"projection": map[string]any{"messages": map[string]any{"preview": map[string]any{"text": "late preview"}}},
			"runs": []any{
				map[string]any{"runId": "other", "output": "other run"},
				map[string]any{"runId": "this", "status": "SUCCEEDED", "output": map[string]any{"role": "assistant", "content": []any{map[string]any{"type": "text", "text": final}}}},
			},
		}
		if got := nativeServiceTurnAnswer(snapshot, "this"); got != final {
			t.Fatalf("got %q, want %q", got, final)
		}
	}
}
