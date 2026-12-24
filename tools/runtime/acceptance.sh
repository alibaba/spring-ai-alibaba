#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
mkdir -p .artifacts
make runtime
node tools/runtime/contract.mjs --check
pnpm exec tsc --strict --noEmit --skipLibCheck --target es2023 --module nodenext conformance/runtime/client-types.ts
pnpm test
mvn -B -ntp -f runtime/pom.xml -Pagentscope test
tools/runtime/probe.sh
POSTGRES_PASSWORD=dummy AGENTRT_WORKER_TOKEN=dummy docker compose --env-file /dev/null -f deploy/runtime/compose.yaml -f deploy/runtime/prebuilt-runtime.yaml config -q
helm lint deploy/runtime/helm
helm template local deploy/runtime/helm >.artifacts/manifest.yaml
node --test --test-concurrency=1 tests/runtime/e2e/*.test.mjs
