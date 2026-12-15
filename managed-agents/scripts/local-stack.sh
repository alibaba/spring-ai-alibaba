#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
set -euo pipefail
service_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
configuration="${MANAGED_AGENTS_ENV_FILE:-$service_dir/deploy/.env}"
if [[ ! -f "$configuration" ]]; then
    echo "Missing $configuration; run deploy/init-env.sh and configure MQ/model bindings first." >&2
    exit 2
fi
exec docker compose --project-name managed-agents --env-file "$configuration" -f "$service_dir/deploy/compose.yaml" "$@"
