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

const agentRevisionSQL = `
ALTER TABLE policy_targets ADD COLUMN resource bytea;
CREATE TRIGGER agent_first_release AFTER INSERT ON agents FOR EACH ROW EXECUTE FUNCTION emit_platform_fact('release');

CREATE FUNCTION refresh_personal_revisions() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE item memories%ROWTYPE;
BEGIN
 item:=CASE WHEN TG_OP='DELETE' THEN OLD ELSE NEW END;
 IF item.path='profile.md' AND item.store_id LIKE 'ms_personal_%' THEN
   INSERT INTO policy_change_outbox(payload)
   SELECT jsonb_build_object('kind','release','revision',nextval('projection_revision'),'owner',owner_id,'agent',agent_id,'version',head_version)
   FROM agents WHERE archived_at IS NULL AND owner_id=(SELECT owner_id FROM memory_stores WHERE store_id=item.store_id);
 END IF;
 RETURN NULL;
END $$;
CREATE TRIGGER personal_revision_change AFTER INSERT OR UPDATE OR DELETE ON memories FOR EACH ROW EXECUTE FUNCTION refresh_personal_revisions();
INSERT INTO policy_change_outbox(payload)
 SELECT jsonb_build_object('kind','release','revision',nextval('projection_revision'),'owner',owner_id,'agent',agent_id,'version',head_version)
 FROM agents a WHERE archived_at IS NULL AND EXISTS (SELECT 1 FROM users u WHERE u.user_id=a.owner_id AND NOT u.disabled) AND head_version>0 AND agent_id ~ '^[0-9a-fA-F-]{36}$';
CREATE TABLE managed_session_index(
 session_id text PRIMARY KEY, tenant text NOT NULL, namespace text NOT NULL, agent_id text NOT NULL, agent_version integer NOT NULL,
 principal text NOT NULL, title text NOT NULL, status text NOT NULL, revision bigint NOT NULL, created_at bigint NOT NULL, updated_at bigint NOT NULL);
CREATE INDEX managed_sessions_by_agent ON managed_session_index(tenant,namespace,agent_id,updated_at DESC,session_id);
`
