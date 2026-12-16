#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
set -euo pipefail
service_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# Persistent volumes survive this command. Destructive volume removal is never implicit.
exec "$service_dir/scripts/local-stack.sh" down "$@"
