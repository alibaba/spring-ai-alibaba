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
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/policychanges"
)

const policyChangeTriggers = `
DROP TRIGGER IF EXISTS account_policy_change ON users;
CREATE TRIGGER account_policy_change AFTER UPDATE OF disabled,roles_csv,auth_version OR DELETE ON users
 FOR EACH ROW EXECUTE FUNCTION emit_policy_change('global');
DROP TRIGGER IF EXISTS share_policy_change ON resource_shares;
CREATE TRIGGER share_policy_change AFTER INSERT OR UPDATE OR DELETE ON resource_shares
 FOR EACH ROW EXECUTE FUNCTION emit_policy_change('global');
DROP TRIGGER IF EXISTS agent_policy_change ON agents;
CREATE TRIGGER agent_policy_change AFTER UPDATE OF archived_at OR DELETE ON agents
 FOR EACH ROW EXECUTE FUNCTION emit_policy_change('global');
DROP TRIGGER IF EXISTS environment_policy_change ON environments;
CREATE TRIGGER environment_policy_change AFTER UPDATE OF archived_at,config_json,api_key_hash OR DELETE ON environments
 FOR EACH ROW EXECUTE FUNCTION emit_policy_change('global');
DROP TRIGGER IF EXISTS memory_policy_change ON memory_stores;
CREATE TRIGGER memory_policy_change AFTER UPDATE OF archived_at OR DELETE ON memory_stores
 FOR EACH ROW EXECUTE FUNCTION emit_policy_change('global');
DROP TRIGGER IF EXISTS vault_policy_change ON vaults;
CREATE TRIGGER vault_policy_change AFTER UPDATE OF archived_at OR DELETE ON vaults
 FOR EACH ROW EXECUTE FUNCTION emit_policy_change('global');
DROP TRIGGER IF EXISTS vault_credential_policy_change ON vault_credentials;
CREATE TRIGGER vault_credential_policy_change AFTER INSERT OR UPDATE OR DELETE ON vault_credentials
 FOR EACH ROW EXECUTE FUNCTION emit_policy_change('global');

`

func (s *Server) PolicyChanges() policychanges.Repository {
	return &policychanges.Postgres{Pool: s.db.Pool}
}

// The revision orders changes to the same row even across concurrent relays and redelivery.
// Only the fingerprint of a login is replicated. No token, secret, or prompt enters the outbox.
const platformProjectionSQL = `
ALTER TABLE policy_change_outbox ADD COLUMN IF NOT EXISTS payload jsonb;
CREATE SEQUENCE IF NOT EXISTS projection_revision;
CREATE OR REPLACE FUNCTION emit_platform_fact() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE fact jsonb; u users%ROWTYPE;
BEGIN
 CASE TG_ARGV[0]
 WHEN 'account' THEN
   u:=CASE WHEN TG_OP='DELETE' THEN OLD ELSE NEW END;
   fact:=jsonb_build_object('user',u.user_id,'username',u.username,'disabled',TG_OP='DELETE' OR u.disabled,'version',u.auth_version);
 WHEN 'login' THEN
   SELECT * INTO u FROM users WHERE user_id=NEW.user_id;
   fact:=jsonb_build_object('user',NEW.user_id,'username',u.username,'version',u.auth_version,
     'fingerprint',NEW.id,'expires',floor(extract(epoch FROM NEW.expires_at)*1000)::bigint,
     'revoked',NEW.revoked_at IS NOT NULL OR u.user_id IS NULL OR u.disabled);
 WHEN 'release' THEN
   fact:=jsonb_build_object('owner',NEW.owner_id,'agent',NEW.agent_id,'version',NEW.head_version);
 END CASE;
 INSERT INTO policy_change_outbox(payload) VALUES(fact || jsonb_build_object('kind',TG_ARGV[0],'revision',nextval('projection_revision')));
 RETURN NULL;
END $$;
DROP TRIGGER IF EXISTS account_policy_change ON users;
CREATE TRIGGER account_policy_change AFTER UPDATE OF disabled,roles_csv,auth_version,username OR DELETE ON users
 FOR EACH ROW EXECUTE FUNCTION emit_platform_fact('account');
CREATE TRIGGER login_policy_change AFTER INSERT OR UPDATE OF revoked_at ON account_login_sessions
 FOR EACH ROW EXECUTE FUNCTION emit_platform_fact('login');
CREATE TRIGGER agent_release_change AFTER UPDATE OF head_version ON agents
 FOR EACH ROW WHEN (OLD.head_version IS DISTINCT FROM NEW.head_version) EXECUTE FUNCTION emit_platform_fact('release');
`
