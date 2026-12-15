#!/bin/sh
# Pi's SDK locates resources and optional modules relative to its package.
# Preserve the installed, platform-specific dependency tree for offline use.
set -eu
stage=$1
pnpm --filter @saa/app-server deploy --legacy --offline --ignore-scripts "$stage/pi-deps"
mv "$stage/pi-deps/node_modules" "$stage/node_modules"
rm -rf "$stage/pi-deps"
rm -f "$stage/node_modules/.modules.yaml" "$stage/node_modules/.pnpm-workspace-state-v1.json"
