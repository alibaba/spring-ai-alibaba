#!/bin/sh
set -eu
pnpm --filter @agentrt/rocketmq deploy --legacy --offline --ignore-scripts "$1"
rm -f "$1/node_modules/.modules.yaml" "$1/node_modules/.pnpm-workspace-state-v1.json"
