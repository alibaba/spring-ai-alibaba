#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
set -euo pipefail
cd "$(dirname "$0")/../deploy"
case "${1:-}" in
    init)
        bash ./init-env.sh --local 2.1.0-dev agentrt-native
        node --env-file=local/.env ../../tools/runtime/managed-config.mjs local/.env.runtime
        exit ;;
    test)
        cd ..
        exec node --env-file=deploy/local/.env control-plane/console/scripts/native-recovery.mjs ;;
esac
exec docker compose -p "${COMPOSE_PROJECT_NAME:-agentrt-independent}" --env-file local/.env --env-file local/.env.runtime -f compose.yaml -f local/compose.yaml -f runtime.yaml "$@"
