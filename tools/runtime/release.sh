#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
if [ "${1:-}" = "--app-only" ]; then
 name=agentrt-app
 dir="${AGENTRT_RELEASE_DIR:-$PWD/.artifacts/release-agentrt-app}"
 pnpm run build
else
 name=agentrt
 dir="${AGENTRT_RELEASE_DIR:-$PWD/.artifacts/release}"
 if [ "${1:-}" != "--built" ]; then make runtime; fi
 if [ "${MANAGED_AGENTSCOPE_WORKER:-false}" = true ]; then
  mvn -B -ntp -f runtime/pom.xml -Pagentscope,managed-worker -pl :agentscope-worker,:agentscope-durable-starter,:hands-sdk -am package -DskipTests
 else
  mvn -B -ntp -f runtime/pom.xml -Pagentscope -pl :agentscope-durable-starter,:hands-sdk -am package -DskipTests
 fi
fi
mkdir -p "$dir"
stage=$(mktemp -d "$dir/package.XXXXXX")
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage"/bin "$stage"/lib "$stage"/sdk
ESBUILD=./node_modules/.bin/esbuild
bundle() {
 "$ESBUILD" "$1" --bundle --platform=node --target=node22 --format=esm --external:@earendil-works/* --external:pg-native --banner:js='import {createRequire as bundleRequire} from "node:module";const require=bundleRequire(import.meta.url);' --outfile="$stage/bin/$2.mjs"
 node --check "$stage/bin/$2.mjs"
 chmod +x "$stage/bin/$2.mjs"
}
bundle runtime/server/dist/index.js runtime
bundle app-server/dist/main.js app-server
cp app-server/dist/index.html app-server/dist/chat.bundle.js app-server/dist/chat.css "$stage/bin/"
tools/runtime/package-pi.sh "$stage"
if [ "$name" = agentrt ]; then
 tools/runtime/package-mq.sh "$stage/mq-deps"
 mv "$stage/mq-deps/node_modules" "$stage/bin/node_modules"
 rm -rf "$stage/mq-deps"
fi
bundle workers/agent/dist/index.js agent-worker
bundle clients/cli/dist/index.js agentrt
bundle clients/acp/dist/index.js acp
ln -s agentrt.mjs "$stage/bin/agentrt"
ln -s acp.mjs "$stage/bin/agentrt-acp"
bundle harnesses/typescript/dist/index.js ts-worker
bundle workers/hands/dist/index.js hands
bundle harnesses/delegation/dist/stdio.js mcp
bundle harnesses/delegation/dist/pi.js pi-extension
if [ "$name" = agentrt ]; then
 for path in runtime/protocol runtime/core runtime/rocketmq runtime/server runtime/storage runtime/connectors app-server sdk/agent/typescript sdk/agent/runtime-ts sdk/adapter/typescript sdk/hands/typescript sdk/hands/mcp workers/agent workers/hands clients/cli clients/acp harnesses/typescript harnesses/pi harnesses/codex harnesses/workspace harnesses/delegation; do
  (cd "$path"; pnpm pack --pack-destination "$stage/sdk" >/dev/null)
 done
 for module in runtime-sdk adapter-sdk hands-sdk spring-ai-adapter spring-ai-worker spring-ai-durable-starter rocketmq-relay agentscope-adapter agentscope-durable-starter agentscope-worker; do
  if [ "$module" = agentscope-worker ] && [ "${MANAGED_AGENTSCOPE_WORKER:-false}" != true ]; then continue; fi
  case "$module" in
   runtime-sdk) path=sdk/agent/runtime-java ;;
   adapter-sdk) path=sdk/adapter/java ;;
   hands-sdk) path=sdk/hands/java ;;
   spring-ai-worker) path=workers/agent/spring-ai ;;
   agentscope-worker) path=workers/agent/agentscope ;;
   agentscope-adapter) path=harnesses/agentscope ;;
   agentscope-durable-starter) path=harnesses/agentscope-starter ;;
   spring-ai-adapter) path=harnesses/spring-ai ;;
   spring-ai-durable-starter) path=harnesses/spring-ai-starter ;;
   rocketmq-relay) path=workers/rocketmq-relay ;;
  esac
  cp "$path/target/$module"-0.1.0.jar "$stage/lib"
 done
fi
mkdir -p "$stage/examples"
(cd examples/runtime; COPYFILE_DISABLE=1 tar --exclude=target -cf - .) | (cd "$stage/examples"; tar -xf -)
bundle examples/runtime/client.mjs client
mv "$stage/bin/client.mjs" "$stage/examples/client.mjs"
mkdir -p "$stage/protocol"
cp conformance/runtime/wire.json conformance/runtime/behavior.json conformance/runtime/program.json runtime/protocol/VERSION "$stage/protocol/"
mkdir -p "$stage/deploy"
sed 's|../../.agentrt/|../.agentrt/|g' deploy/runtime/compose.yaml > "$stage/deploy/compose.yaml"
cp deploy/runtime/prebuilt-runtime.yaml "$stage/deploy/"
cp tools/runtime/model-routes.mjs tests/runtime/e2e/fixture.mjs tests/runtime/e2e/responses.mjs "$stage/bin/"
sed 's|examples/runtime/|examples/|g' tools/runtime/config.mjs > "$stage/bin/config.mjs"
cp runtime/protocol/openapi.json runtime/protocol/schema.json "$stage/"
mkdir -p "$stage/docs"
cp docs/runtime/compatibility.md docs/runtime/agents.md docs/runtime/programs.md "$stage/docs/"
# Keep the platform instructions reachable from the standalone distribution.
sed -n '/^## 使用独立 Durable Runtime/,/^## 平台变更推送与故障验证/{ /^## 平台变更推送与故障验证/d; p; }' cloud-agents/deploy/README.md |
 sed 's|../../runtime/README.md|../README.md|g;s|../../docs/runtime/architecture.md|architecture.md|g' >"$stage/docs/managed-agents.md"
sed 's|../cloud-agents/deploy/README.md|docs/managed-agents.md|g;s|../docs/runtime/|docs/|g;s|../README.md#目录导航|docs/architecture.md|g' runtime/README.md >"$stage/README.md"
sed 's|../../cloud-agents/deploy/README.md|managed-agents.md|g' docs/runtime/architecture.md >"$stage/docs/architecture.md"
cp -R deploy/runtime/helm "$stage/helm"
if [ "$name" = agentrt ]; then bundle tools/runtime/exercise.mjs exercise; fi
cp tools/runtime/local-dist.sh "$stage/start.sh"
find "$stage" -name '*.map' -delete
"$stage/bin/agentrt" --help >/dev/null
os=$(uname -m)
(cd "$stage"; COPYFILE_DISABLE=1 tar czf "$dir/$name-0.1.0-$os.tar.gz" .)
(cd "$dir"; shasum -a 256 "$name-0.1.0-$os.tar.gz" > SHA256SUMS; shasum -a 256 -c SHA256SUMS)
