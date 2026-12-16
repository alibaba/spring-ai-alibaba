#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
# Run as the schema owner after migration; use standard PGHOST/PGPORT/PGUSER/PGPASSWORD/PGDATABASE.
set -euo pipefail
: "${CONTROL_DB_PASSWORD:?Required}" "${SERVICE_DB_PASSWORD:?Required}" "${HANDS_DB_PASSWORD:?Required}"
export CONTROL_DB_PASSWORD SERVICE_DB_PASSWORD HANDS_DB_PASSWORD
psql -X -v ON_ERROR_STOP=1 <<'SQL'
\getenv control_password CONTROL_DB_PASSWORD
\getenv service_password SERVICE_DB_PASSWORD
\getenv hands_password HANDS_DB_PASSWORD
SELECT 'CREATE ROLE managed_control LOGIN' WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='managed_control') \gexec
SELECT 'CREATE ROLE managed_service LOGIN' WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='managed_service') \gexec
SELECT 'CREATE ROLE managed_hands LOGIN' WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='managed_hands') \gexec
ALTER ROLE managed_control PASSWORD :'control_password';
ALTER ROLE managed_service PASSWORD :'service_password';
ALTER ROLE managed_hands PASSWORD :'hands_password';
GRANT USAGE ON SCHEMA cp,rt TO managed_control;
GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA cp,rt TO managed_control;
GRANT USAGE,SELECT ON ALL SEQUENCES IN SCHEMA cp,rt TO managed_control;
ALTER DEFAULT PRIVILEGES IN SCHEMA cp,rt GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO managed_control;
ALTER DEFAULT PRIVILEGES IN SCHEMA cp,rt GRANT USAGE,SELECT ON SEQUENCES TO managed_control;
GRANT USAGE ON SCHEMA durable TO managed_service,managed_hands;
GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA durable TO managed_service,managed_hands;
GRANT USAGE,SELECT ON ALL SEQUENCES IN SCHEMA durable TO managed_service,managed_hands;
ALTER DEFAULT PRIVILEGES IN SCHEMA durable GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO managed_service,managed_hands;
ALTER DEFAULT PRIVILEGES IN SCHEMA durable GRANT USAGE,SELECT ON SEQUENCES TO managed_service,managed_hands;
SQL
