#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
export MANAGED_RUNTIME_ROOT="$PWD"
pnpm run build
export MANAGED_AGENTSCOPE_WORKER=true
mvn -B -ntp -T1 -f runtime/pom.xml -Pagentscope,managed-worker -pl :spring-ai-worker,:agentscope-worker -am package -DskipTests
if command -v codex >/dev/null 2>&1; then export AGENTRT_CODEX_BIN="${AGENTRT_CODEX_BIN:-$(command -v codex)}"; fi
node --test --test-concurrency=1 tests/runtime/deploy/harness.mjs tests/runtime/deploy/app-server.mjs tests/runtime/deploy/codex.mjs tests/runtime/deploy/workspace.mjs
mvn -B -ntp -T1 -pl cloud-agents/agent-service,cloud-agents/tool-worker -am test \
  -Dtest=RemoteSessionsIntegrationTest,RuntimeHandsTest -Dsurefire.failIfNoSpecifiedTests=false
