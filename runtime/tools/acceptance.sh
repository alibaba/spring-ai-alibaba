#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
mkdir -p .artifacts
make all
node tools/contract.mjs --check
pnpm exec tsc --strict --noEmit --skipLibCheck --target es2023 --module nodenext conformance/client-types.ts
pnpm test
mvn -B -ntp -f java/pom.xml -Pagentscope test
tools/probe.sh
POSTGRES_PASSWORD=dummy SAA_WORKER_TOKEN=dummy docker compose --env-file /dev/null -f deploy/compose.yaml -f deploy/prebuilt-runtime.yaml config -q
helm lint deploy/helm
helm template local deploy/helm >.artifacts/manifest.yaml
node --test --test-concurrency=1 tests/e2e/*.test.mjs
