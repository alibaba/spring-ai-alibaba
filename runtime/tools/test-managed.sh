#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
export MANAGED_RUNTIME_ROOT="$PWD"
pnpm run build
export MANAGED_AGENTSCOPE_WORKER=true
mvn -B -ntp -T1 -f java/pom.xml -Pagentscope,managed-worker -pl spring-ai-worker,agentscope-worker -am package -DskipTests
if command -v codex >/dev/null 2>&1; then export SAA_CODEX_BIN="${SAA_CODEX_BIN:-$(command -v codex)}"; fi
node --test --test-concurrency=1 tests/deploy/harness.mjs tests/deploy/app-server.mjs tests/deploy/codex.mjs tests/deploy/workspace.mjs
cd ..
mvn -B -ntp -T1 -pl managed-agents/agent-service,managed-agents/tool-worker -am test \
  -Dtest=RemoteSessionsIntegrationTest,RuntimeHandsTest -Dsurefire.failIfNoSpecifiedTests=false
