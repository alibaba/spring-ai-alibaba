#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
if [ "${1:-}" != "--built" ]; then make runtime; fi
mkdir -p .artifacts
stage=$(mktemp -d "$PWD/.artifacts/images.XXXXXX")
trap 'rm -rf "$stage"' EXIT
cp workers/agent/spring-ai/target/spring-ai-worker-0.1.0.jar "$stage/worker.jar"
cp tests/runtime/e2e/fixture.mjs tests/runtime/e2e/responses.mjs "$stage/"
find "$stage" -name '*.map' -delete
ESBUILD=./node_modules/.bin/esbuild
"$ESBUILD" runtime/server/dist/index.js --bundle --platform=node --target=node22 --format=esm --external:pg-native --banner:js='import {createRequire as bundleRequire} from "node:module";const require=bundleRequire(import.meta.url);' --outfile="$stage/runtime.mjs"
"$ESBUILD" workers/agent/dist/index.js --external:@earendil-works/* --bundle --platform=node --target=node22 --format=esm --banner:js='import {createRequire as bundleRequire} from "node:module";const require=bundleRequire(import.meta.url);' --outfile="$stage/agent-worker.mjs"
node --check "$stage/runtime.mjs"
node --check "$stage/agent-worker.mjs"
tools/runtime/package-pi.sh "$stage"
tools/runtime/package-mq.sh "$stage/mq-deps"
for name in runtime node-worker worker; do
 docker build -t "${AGENTRT_IMAGE_PREFIX:-agentrt}-$name:0.1.0" --target "$name" -f deploy/runtime/Dockerfile.release "$stage"
done
