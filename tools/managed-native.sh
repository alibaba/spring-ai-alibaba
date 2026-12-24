#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
set -euo pipefail
base=$(cd "$(dirname "$0")/.." && pwd)
sdk_check="$base/tools/managed-sdk.py"
if [[ "${1:-}" == sdk && "${2:-}" != "" ]]; then
    sdk_source=$(cd "$2" && pwd)
fi
cd "$base"
build_clients() {
    pnpm run build
}

case "${1:-}" in
    cli|acp)
        client=$1
        shift
        entry="$PWD/clients/$client/dist/index.js"
        cd - >/dev/null
        AGENTRT_MODE=cloud exec node "$entry" "$@" ;;
    test-bundle)
        bundle=$(cd "${2:?Supply a running distribution directory}" && pwd)
        export AGENTRT_TEST_BUNDLE="$bundle" AGENTRT_TEST_JAVA_CP="$bundle/java/*"
        unset AGENTRT_TEST_RESTART AGENTRT_TEST_TEAM_FAULTS
        exec node --env-file="$bundle/local/.env" tests/e2e/personal-management.mjs --team-only ;;
    release)
        target=${2:?Specify a new distribution directory}
        [[ ! -e "$target" ]] || { echo 'Use a new output directory' >&2; exit 1; }
        "$base/tools/managed-native.sh" init
        "$base/tools/managed-native.sh" build
        node --test conformance/managed-contract.test.mjs
        "$base/tools/managed-native.sh" up -d --wait
        "$base/tools/managed-native.sh" sdk-info
        "$base/tools/managed-native.sh" test-clients
        "$base/tools/managed-native.sh" bundle "$target"
        python3 "$target/run.py" verify ;;
    check-pi-config)
        if [[ ${2:-} == --stdin ]]; then
            exec node cloud-agents/scripts/check-pi-config.mjs
        fi
        cloud-agents/scripts/native-local.sh config --format json | node cloud-agents/scripts/check-pi-config.mjs ;;
    drain-status)
        if [[ ${2:-} == --local ]]; then
            exec cloud-agents/scripts/native-local.sh exec -T db psql -U managed_agents -d managed_agents -X -v ON_ERROR_STOP=1 <cloud-agents/deploy/pi-drain.sql
        fi
        exec psql -X -v ON_ERROR_STOP=1 -f cloud-agents/deploy/pi-drain.sql ;;
    check-pi)
        exec node cloud-agents/scripts/check-pi.mjs ;;
    test-pi-live)
        AGENTRT_TEST_QWEN=1 exec node tests/runtime/managed-gateway.mjs ;;
    test-pi)
        exec node tests/runtime/managed-gateway.mjs ;;
    test-outage)
        exec node --env-file=cloud-agents/deploy/local/.env tests/e2e/control-outage.mjs ;;
    test-devices)
        exec node --env-file=cloud-agents/deploy/local/.env tests/e2e/personal-management.mjs --devices-only ;;
    test-clients|test-management|test-sharing|test-tasks|test-team|test-delivery)
        mkdir -p .artifacts/ma-personal
        mvn -B -ntp -T1 -pl sdk/agent/java -am package -DskipTests dependency:build-classpath \
            -DincludeScope=runtime -Dmdep.outputFile="$PWD/.artifacts/ma-personal/managed-classpath.txt"
        env_file=cloud-agents/deploy/local/.env
        if [[ "$1" == test-delivery ]]; then
            exec node --env-file="$env_file" tests/e2e/personal-management.mjs --delivery-only
        fi
        if [[ "$1" == test-team ]]; then
            exec node --env-file="$env_file" tests/e2e/personal-management.mjs --team-only
        fi
        if [[ "$1" == test-tasks ]]; then
            exec node --env-file="$env_file" tests/e2e/personal-management.mjs --tasks-only
        fi
        if [[ "$1" == test-sharing ]]; then
            exec node --env-file="$env_file" tests/e2e/personal-management.mjs --sharing-only
        fi
        if [[ "$1" == test-clients ]]; then
            node --env-file="$env_file" tests/e2e/personal-native.mjs
            node --env-file="$env_file" tests/e2e/personal-management.mjs --devices-only
            node --env-file="$env_file" tests/e2e/personal-management.mjs --sharing-only
            node --env-file="$env_file" tests/e2e/personal-management.mjs --tasks-only
            node --env-file="$env_file" tests/e2e/personal-management.mjs --team-only
            node --env-file="$env_file" tests/e2e/personal-management.mjs --delivery-only
        fi
        exec node --env-file="$env_file" tests/e2e/personal-management.mjs ;;
    clients)
        build_clients
        exec cloud-agents/scripts/build-local-images.sh control-plane ;;
    bundle)
        exec python3 "$base/tools/managed-release.py" bundle "${2:?Specify a new distribution directory}" ;;
    sdk-info)
        exec python3 "$sdk_check" running ;;
    sdk)
        cd "${sdk_source:?Specify the AgentScope Java checkout to install 2.1.0-SNAPSHOT from}"
        revision=$(git rev-parse HEAD)
        dirty=$(git status --porcelain)

        modules=(
            agentscope-core agentscope-harness agentscope-durable-{runtime,worker}
            agentscope-durable-adapter-harness-agentscope
            agentscope-extensions-durable-{jdbc,mcp,objects,rocketmq,sandbox}
            agentscope-extensions-model-{anthropic,openai,openai-official}
            agentscope-extensions-redis
            agentscope-extensions-sandbox-e2b
        )
        list=$(IFS=,; echo "${modules[*]/#/:}")
        mvn -B -ntp -T1C -pl "$list,:agentscope-dependencies-bom,:agentscope-bom" -am clean install -DskipTests -Dmaven.javadoc.skip=true
        [[ "$revision" == "$(git rev-parse HEAD)" ]] || { echo "SDK checkout changed during build" >&2; exit 1; }
        if [[ -n "$(git status --porcelain)" ]]; then dirty=yes; fi
        exec python3 "$sdk_check" record "$revision" "${dirty:+yes}" "${modules[@]}" ;;
    build)
        build_clients
        mvn -B -ntp -T1 clean verify
        if [[ -f "$base/.artifacts/managed-sdk.json" ]]; then
            python3 "$sdk_check" built
        fi
        pnpm install --frozen-lockfile
        AGENTRT_IMAGE_PREFIX=agentrt-independent tools/runtime/images.sh
        exec cloud-agents/scripts/build-local-images.sh ;;
    *) exec cloud-agents/scripts/native-local.sh "$@" ;;
esac
