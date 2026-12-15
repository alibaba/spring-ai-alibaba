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
	"context"
	"encoding/json"
	"log/slog"
	"time"
)

// Releases remain discoverable even when the outbox is pruned. Concurrent
// profile edits cannot lower an already committed Agent version.
const releaseLookupSQL = `
CREATE TABLE agent_release_heads(
 owner_id text NOT NULL,agent_id text NOT NULL,head_version integer NOT NULL,revision bigint NOT NULL,
 PRIMARY KEY (owner_id,agent_id));
CREATE INDEX agent_release_order ON agent_release_heads(revision);
CREATE FUNCTION remember_agent_release() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO agent_release_heads AS h(owner_id,agent_id,head_version,revision)
 VALUES(NEW.payload->>'owner',NEW.payload->>'agent',(NEW.payload->>'version')::int,(NEW.payload->>'revision')::bigint)
 ON CONFLICT(owner_id,agent_id) DO UPDATE SET head_version=greatest(h.head_version,excluded.head_version),revision=excluded.revision
 WHERE h.revision<excluded.revision;
 RETURN NULL;
END $$;
CREATE TRIGGER remember_agent_release AFTER INSERT ON policy_change_outbox
 FOR EACH ROW WHEN (NEW.payload->>'kind'='release') EXECUTE FUNCTION remember_agent_release();
INSERT INTO policy_change_outbox(payload)
 SELECT jsonb_build_object('kind','release','revision',nextval('projection_revision'),'owner',owner_id,'agent',agent_id,'version',head_version)
 FROM agents a WHERE archived_at IS NULL AND EXISTS (SELECT 1 FROM users u WHERE u.user_id=a.owner_id AND NOT u.disabled)
 AND head_version>0 AND agent_id ~ '^[0-9a-fA-F-]{36}$';
`

// An immediate hint closes the read-after-publish window for other clients.
// The transactional RocketMQ outbox still delivers it if this bounded call fails.
func (s *Server) NotifyRelease(ctx context.Context, owner, agent, store string) {
	if s.db == nil || s.cfg.AgentServiceURL == "" || s.cfg.InternalToken == "" {
		return
	}
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	rows, err := s.db.Pool.Query(ctx, `SELECT agent_id,head_version,revision FROM agent_release_heads WHERE owner_id=$1 AND ($2='' OR agent_id=$2)`, owner, agent)
	if err != nil {
		slog.Warn("release hint pending", "error", err)
		return
	}
	defer rows.Close()
	var facts []map[string]any
	for rows.Next() {
		var id string
		var version int
		var revision int64
		if err = rows.Scan(&id, &version, &revision); err != nil {
			return
		}
		if store != "" {
			personal, _ := personalIDs(owner, id)
			if personal != store {
				continue
			}
		}
		facts = append(facts, map[string]any{"payload": map[string]any{"kind": "release", "owner": owner, "agent": id, "version": version, "revision": revision}})
	}
	if rows.Err() != nil || len(facts) == 0 {
		return
	}
	body := map[string]any{"context": map[string]any{"version": 1, "permissionExpiresAt": time.Now().Add(10 * time.Second).UnixMilli()}, "changes": facts}
	if _, err = s.managedRuntimePost(ctx, owner, "/internal/platform/revisions/notify", body); err != nil {
		slog.Warn("release hint pending, relying on MQ", "agent", agent)
	}
}

func (s *Server) PublishedAgents(ctx context.Context, after int64) ([]json.RawMessage, error) {
	rows, err := s.db.Pool.Query(ctx, `SELECT jsonb_build_object('payload',jsonb_build_object('kind','release','owner',h.owner_id,'agent',h.agent_id,'version',h.head_version,'revision',h.revision))
 FROM agent_release_heads h JOIN agents a USING(owner_id,agent_id) JOIN users u ON u.user_id=h.owner_id
 WHERE a.archived_at IS NULL AND NOT u.disabled AND h.revision>$1 ORDER BY h.revision LIMIT 100`, after)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	results := []json.RawMessage{}
	for rows.Next() {
		var data json.RawMessage
		if err = rows.Scan(&data); err != nil {
			return nil, err
		}
		results = append(results, data)
	}
	return results, rows.Err()
}
