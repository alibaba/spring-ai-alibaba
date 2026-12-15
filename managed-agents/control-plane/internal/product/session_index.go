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
	"errors"
)

// The management projection deliberately has no contract, ACL, conversation or execution state.
type SessionSummary struct {
	ID        string `json:"id"`
	Tenant    string `json:"tenant"`
	Namespace string `json:"namespace"`
	Agent     string `json:"agentId"`
	Version   int    `json:"agentVersion"`
	Principal string `json:"principal"`
	Title     string `json:"title"`
	Status    string `json:"status"`
	Revision  int64  `json:"revision"`
	Created   int64  `json:"createdAt"`
	Updated   int64  `json:"updatedAt"`
}

func (s *Server) ApplySessionIndex(ctx context.Context, data []byte) error {
	var v SessionSummary
	if json.Unmarshal(data, &v) != nil || v.ID == "" || v.Principal == "" || v.Tenant == "" || v.Namespace == "" || v.Agent == "" || v.Version <= 0 || v.Revision <= 0 || v.Created <= 0 ||
		(v.Status != "active" && v.Status != "archived" && v.Status != "deleted") {
		return errors.New("invalid Session summary")
	}
	_, err := s.db.Pool.Exec(ctx, `INSERT INTO managed_session_index AS i(session_id,tenant,namespace,agent_id,agent_version,principal,title,status,revision,created_at,updated_at)
 VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)
 ON CONFLICT(session_id) DO UPDATE SET title=excluded.title,status=excluded.status,revision=excluded.revision,updated_at=excluded.updated_at
 WHERE (i.tenant,i.namespace,i.agent_id,i.principal)=(excluded.tenant,excluded.namespace,excluded.agent_id,excluded.principal)
 AND i.revision<excluded.revision AND i.status<>'deleted'`, v.ID, v.Tenant, v.Namespace, v.Agent, v.Version, v.Principal, v.Title, v.Status, v.Revision, v.Created, v.Updated)
	return err
}

func (s *Server) SessionIndex(ctx context.Context, tenant, namespace, agent, principal string, limit, offset int) ([]SessionSummary, error) {
	rows, err := s.db.Pool.Query(ctx, `SELECT session_id,agent_version,title,status,revision,created_at,updated_at FROM managed_session_index
 WHERE tenant=$1 AND namespace=$2 AND agent_id=$3 AND principal=$4
 ORDER BY updated_at DESC,session_id LIMIT $5 OFFSET $6`, tenant, namespace, agent, principal, limit, offset)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	entries := []SessionSummary{}
	for rows.Next() {
		v := SessionSummary{Tenant: tenant, Namespace: namespace, Agent: agent, Principal: principal}
		if err = rows.Scan(&v.ID, &v.Version, &v.Title, &v.Status, &v.Revision, &v.Created, &v.Updated); err != nil {
			return nil, err
		}
		entries = append(entries, v)
	}
	return entries, rows.Err()
}
