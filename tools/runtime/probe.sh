#!/bin/sh
set -eu
mkdir -p .artifacts
dir=$(mktemp -d "$PWD/.artifacts/probe.XXXXXX")
trap 'rm -f "$dir/checkpoint.json"; rmdir "$dir"' EXIT
probe() {
  java -cp workers/agent/spring-ai/target/spring-ai-worker-0.1.0.jar com.alibaba.cloud.ai.durable.RecoveryProbe "$1" "$dir/checkpoint.json"
}
probe write
probe resume
