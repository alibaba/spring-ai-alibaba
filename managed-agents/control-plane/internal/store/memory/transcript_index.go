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

package memory

import (
	"context"
	"time"

	"github.com/google/uuid"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
)

type transcriptIndexRepo struct{ s *Store }

func (r *transcriptIndexRepo) Upsert(_ context.Context, idx *store.SessionTranscriptIndex) error {
	if idx == nil {
		return nil
	}
	r.s.mu.Lock()
	defer r.s.mu.Unlock()
	if r.s.transcriptIndex == nil {
		r.s.transcriptIndex = make(map[uuid.UUID]store.SessionTranscriptIndex)
	}
	cp := *idx
	if cp.UpdatedAt.IsZero() {
		cp.UpdatedAt = time.Now().UTC()
	}
	r.s.transcriptIndex[cp.SessionFK] = cp
	return nil
}

func (r *transcriptIndexRepo) Get(_ context.Context, sessionFK uuid.UUID) (*store.SessionTranscriptIndex, error) {
	r.s.mu.RLock()
	defer r.s.mu.RUnlock()
	if r.s.transcriptIndex == nil {
		return nil, store.ErrNotFound
	}
	idx, ok := r.s.transcriptIndex[sessionFK]
	if !ok {
		return nil, store.ErrNotFound
	}
	cp := idx
	return &cp, nil
}
