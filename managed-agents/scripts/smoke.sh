#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
set -euo pipefail
base="${MANAGED_AGENTS_URL:-http://localhost:18080}"
curl --fail --silent --show-error "$base/actuator/health"
echo
