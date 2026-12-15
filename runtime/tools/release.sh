#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
if [ "${1:-}" = "--app-only" ]; then
 name=saa-app
 dir="${SAA_RELEASE_DIR:-$PWD/.artifacts/release-saa-app}"
 make ts
else
 name=saa
 dir="${SAA_RELEASE_DIR:-$PWD/.artifacts/release}"
 if [ "${1:-}" != "--built" ]; then make all; fi
 if [ "${MANAGED_AGENTSCOPE_WORKER:-false}" = true ]; then
  mvn -B -ntp -f java/pom.xml -Pagentscope,managed-worker -pl agentscope-worker -am clean package -DskipTests
 else
  mvn -B -ntp -f java/pom.xml -Pagentscope -pl agentscope-adapter -am clean package -DskipTests
 fi
fi
mkdir -p "$dir"
stage=$(mktemp -d "$dir/package.XXXXXX")
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage"/bin "$stage"/lib "$stage"/sdk
ESBUILD=./node_modules/.bin/esbuild
bundle() {
 "$ESBUILD" "$1" --bundle --platform=node --target=node22 --format=esm --external:@earendil-works/* --external:pg-native --banner:js='import {createRequire} from "node:module";const require=createRequire(import.meta.url);' --outfile="$stage/bin/$2.mjs"
 chmod +x "$stage/bin/$2.mjs"
}
bundle server/dist/index.js runtime
bundle app-server/dist/main.js app-server
cp app-server/dist/index.html app-server/dist/chat.bundle.js app-server/dist/chat.css "$stage/bin/"
tools/package-pi.sh "$stage"
bundle app-server/dist/worker.js agent-worker
bundle clients/cli/dist/index.js saa
bundle clients/acp/dist/index.js acp
bundle workers/typescript/dist/index.js ts-worker
bundle workers/hands/dist/index.js hands
bundle adapters/harness-tools/dist/stdio.js mcp
if [ "$name" = saa ]; then
 for path in protocol sdk/* core server app-server storage connectors workers/* clients/cli clients/acp adapters/harness-tools; do
  (cd "$path"; pnpm pack --pack-destination "$stage/sdk" >/dev/null)
 done
 for module in agent-sdk adapter-sdk spring-ai-adapter spring-ai-worker spring-ai-durable-starter rocketmq-relay agentscope-adapter agentscope-worker; do
  if [ "$module" = agentscope-worker ] && [ "${MANAGED_AGENTSCOPE_WORKER:-false}" != true ]; then continue; fi
  cp "java/$module/target/$module"-0.1.0.jar "$stage/lib"
 done
fi
cp -R examples "$stage/"
bundle examples/client.mjs client
mv "$stage/bin/client.mjs" "$stage/examples/client.mjs"
mkdir -p "$stage/protocol"
cp conformance/wire.json conformance/behavior.json conformance/program.json protocol/VERSION "$stage/protocol/"
mkdir -p "$stage/deploy"
cp deploy/compose.yaml deploy/prebuilt-runtime.yaml "$stage/deploy/"
cp tools/model-routes.mjs tools/config.mjs tests/e2e/fixture.mjs tests/e2e/responses.mjs "$stage/bin/"
cp protocol/openapi.json protocol/schema.json "$stage/"
mkdir -p "$stage/docs"
cp docs/compatibility.md docs/programs.md "$stage/docs/"
# Keep the platform instructions reachable from the standalone distribution.
sed -n '/^## 使用独立 Durable Runtime/,/^## 平台变更推送与故障验证/{ /^## 平台变更推送与故障验证/d; p; }' ../managed-agents/deploy/README.md |
 sed 's|../../runtime/README.md|../README.md|g;s|../../runtime/docs/architecture.md|architecture.md|g' >"$stage/docs/managed-agents.md"
sed 's|../managed-agents/deploy/README.md|docs/managed-agents.md|g' README.md >"$stage/README.md"
sed 's|../../managed-agents/deploy/README.md|managed-agents.md|g' docs/architecture.md >"$stage/docs/architecture.md"
cp -R deploy/helm "$stage/helm"
if [ "$name" = saa ]; then bundle tools/exercise.mjs exercise; fi
cp tools/local-dist.sh "$stage/start.sh"
find "$stage" -name '*.map' -delete
"$stage/bin/saa.mjs" --help >/dev/null
os=$(uname -m)
(cd "$stage"; COPYFILE_DISABLE=1 tar czf "$dir/$name-0.1.0-$os.tar.gz" .)
(cd "$dir"; shasum -a 256 "$name-0.1.0-$os.tar.gz" > SHA256SUMS; shasum -a 256 -c SHA256SUMS)
