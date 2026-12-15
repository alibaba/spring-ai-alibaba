#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
if [ "${1:-}" != "--built" ]; then make all; fi
mkdir -p .artifacts
stage=$(mktemp -d "$PWD/.artifacts/images.XXXXXX")
trap 'rm -rf "$stage"' EXIT
cp java/spring-ai-worker/target/spring-ai-worker-0.1.0.jar "$stage/worker.jar"
cp tests/e2e/fixture.mjs tests/e2e/responses.mjs "$stage/"
find "$stage" -name '*.map' -delete
ESBUILD=./node_modules/.bin/esbuild
"$ESBUILD" server/dist/index.js --bundle --platform=node --target=node22 --format=esm --external:pg-native --banner:js='import {createRequire} from "node:module";const require=createRequire(import.meta.url);' --outfile="$stage/runtime.mjs"
"$ESBUILD" app-server/dist/worker.js --external:@earendil-works/* --bundle --platform=node --target=node22 --format=esm --banner:js='import {createRequire} from "node:module";const require=createRequire(import.meta.url);' --outfile="$stage/agent-worker.mjs"
tools/package-pi.sh "$stage"
for name in runtime node-worker worker; do
 docker build -t "${SAA_IMAGE_PREFIX:-saa}-$name:0.1.0" --target "$name" -f deploy/Dockerfile.release "$stage"
done
