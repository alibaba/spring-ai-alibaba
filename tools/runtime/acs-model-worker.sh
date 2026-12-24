#!/bin/sh
# Start a local model worker for the retained ACS test environment.
set +x
set -eu
umask 077
cd "$(dirname "$0")/../.."
namespace=${AGENTRT_NAMESPACE:-agentrt-durable-runtime}
model=qwen4-max
jar=${AGENTRT_WORKER_JAR:-workers/agent/spring-ai/target/spring-ai-worker-0.1.0.jar}
: "${DASHSCOPE_API_KEY:?Set DASHSCOPE_API_KEY in the local environment}"
key=$DASHSCOPE_API_KEY
unset DASHSCOPE_API_KEY
test -r "$jar" || { echo "Build the Spring AI worker with make runtime in the repository root first." >&2; exit 1; }
access=$(kubectl -n "$namespace" get secret access-model -o jsonpath='{.data.token}' | base64 -d)
test -n "$access" || { echo "No model worker credential in $namespace" >&2; exit 1; }
log=$(mktemp)
worker=
tunnel=
cleanup() {
  if [ -n "$worker" ]; then kill "$worker" 2>/dev/null || true; fi
  if [ -n "$tunnel" ]; then kill "$tunnel" 2>/dev/null || true; fi
  wait || true
  rm "$log"
}
trap cleanup EXIT
trap 'exit 0' INT TERM HUP
kubectl -n "$namespace" port-forward --address=127.0.0.1 svc/durable-execution :8100 >"$log" 2>&1 &
tunnel=$!
for i in $(seq 1 30); do
  port=$(sed -nE 's/^Forwarding from 127.0.0.1:([0-9]+) .*/\1/p' "$log" | head -1)
  if [ -n "$port" ] && curl -fs --max-time 2 "http://127.0.0.1:$port/readyz" >/dev/null; then
    echo "Connected to $namespace/durable-execution. Starting local $model model worker."
    AGENTRT_URL="http://127.0.0.1:$port" AGENTRT_TOKEN="$access" AGENTRT_STREAM=false \
      AGENTRT_MODEL_PROXY=false AGENTRT_MODEL="$model" OPENAI_API_KEY="$key" \
      OPENAI_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1 \
      java -XX:ActiveProcessorCount=2 -Xmx512m -jar "$jar" &
    worker=$!
    unset access key
    while kill -0 "$worker" 2>/dev/null && kill -0 "$tunnel" 2>/dev/null; do sleep 1; done
    echo "Worker or port forward stopped." >&2
    exit 1
  fi
  kill -0 "$tunnel" 2>/dev/null || break
  sleep 1
done
echo "Cannot reach $namespace/durable-execution" >&2
exit 1
