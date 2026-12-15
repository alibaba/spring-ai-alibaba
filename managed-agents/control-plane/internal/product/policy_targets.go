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
	"time"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/policychanges"
	"github.com/google/uuid"
)

// A representative Session identifies a scope. No credentials or execution data
// are copied into this index. Backfill logins issued before the upgrade once.
const policyTargetSQL = `
CREATE TABLE policy_targets(
 scope_id text PRIMARY KEY, tenant text NOT NULL, namespace text NOT NULL, application_id text NOT NULL,
 session_id uuid NOT NULL, revision bigint NOT NULL DEFAULT 1, next_at timestamptz NOT NULL DEFAULT now(),
 touched_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX policy_targets_next ON policy_targets(next_at);
UPDATE account_login_sessions SET revoked_at=revoked_at WHERE expires_at>now();
`

type PolicyTarget struct {
	Scope, Tenant, Namespace, Application string
	Resource                              []byte
	Session                               uuid.UUID
	Revision                              int64
}

func (s *Server) TrackPolicy(ctx context.Context, target PolicyTarget) error {
	if s.db == nil {
		return nil
	}
	_, err := s.db.Pool.Exec(ctx, `INSERT INTO policy_targets(scope_id,tenant,namespace,application_id,session_id,resource)
 VALUES($1,$2,$3,$4,$5,$6) ON CONFLICT(scope_id) DO UPDATE SET session_id=excluded.session_id,resource=excluded.resource,touched_at=now()`,
		target.Scope, target.Tenant, target.Namespace, target.Application, target.Session, target.Resource)
	return err
}

// Mark matching projections in a single statement before acknowledging the
// originating outbox rows. A concurrent update wins over an in-flight refresh.
func (s *Server) SchedulePolicies(ctx context.Context, batch []policychanges.Change) error {
	var scopes []map[string]string
	for _, c := range batch {
		if len(c.Payload) > 0 && string(c.Payload) != "null" {
			var fact struct{ Kind string }
			if err := json.Unmarshal(c.Payload, &fact); err != nil {
				return err
			}
			if fact.Kind != "account" {
				continue
			}
		}
		scopes = append(scopes, map[string]string{"t": c.Tenant, "n": c.Namespace, "a": c.ApplicationID})
	}
	if len(scopes) == 0 {
		return nil
	}
	_, err := s.db.Pool.Exec(ctx, `UPDATE policy_targets p SET revision=revision+1,next_at=now()
 WHERE EXISTS (SELECT 1 FROM jsonb_to_recordset($1::jsonb) x(t text,n text,a text)
 WHERE (x.t='' OR x.t=p.tenant) AND (x.n='' OR x.n=p.namespace) AND (x.a='' OR x.a=p.application_id))`, scopes)
	return err
}

// A short lease covers a publisher crash. Active scopes renew before access expires.
func (s *Server) DuePolicies(ctx context.Context) ([]PolicyTarget, error) {
	rows, err := s.db.Pool.Query(ctx, `WITH due AS (SELECT scope_id FROM policy_targets WHERE next_at<=now()
 ORDER BY next_at LIMIT 48 FOR UPDATE SKIP LOCKED)
 UPDATE policy_targets t SET next_at=now()+interval '30 seconds' FROM due WHERE due.scope_id=t.scope_id
 RETURNING t.scope_id,t.tenant,t.namespace,t.session_id,t.revision,t.resource`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var targets []PolicyTarget
	for rows.Next() {
		var t PolicyTarget
		if err = rows.Scan(&t.Scope, &t.Tenant, &t.Namespace, &t.Session, &t.Revision, &t.Resource); err != nil {
			return nil, err
		}
		targets = append(targets, t)
	}
	return targets, rows.Err()
}

func (s *Server) DeliveredPolicy(ctx context.Context, t PolicyTarget, renew bool) error {
	if !renew && len(t.Resource) == 0 {
		_, err := s.db.Pool.Exec(ctx, `DELETE FROM policy_targets WHERE scope_id=$1 AND revision=$2 AND session_id=$3`, t.Scope, t.Revision, t.Session)
		return err
	}
	_, err := s.db.Pool.Exec(ctx, `UPDATE policy_targets SET next_at=$3 WHERE scope_id=$1 AND revision=$2`, t.Scope, t.Revision, time.Now().Add(30*time.Minute))
	return err
}

func (s *Server) RevisionTarget(ctx context.Context, scope string) (PolicyTarget, error) {
	t := PolicyTarget{Scope: scope}
	err := s.db.Pool.QueryRow(ctx, `SELECT tenant,namespace,resource FROM policy_targets WHERE scope_id=$1 AND resource IS NOT NULL`, scope).Scan(&t.Tenant, &t.Namespace, &t.Resource)
	return t, err
}
