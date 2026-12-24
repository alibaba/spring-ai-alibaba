#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
# Build only the native platform, using the executable JARs from Maven verify.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=${IMAGE_REPOSITORY:-agentrt-native}
version=${SERVICE_VERSION:-2.1.0-dev}
revision=${REVISION:-2.1.0-SNAPSHOT}
if [ "$#" -eq 0 ]; then
    set -- gateway control-plane agent-service tool-worker
fi
for role in "$@"; do
    tag="$repo/managed-agents-$role:$version"
    folder=$role
    suffix=-exec
    base=${JAVA_BASE_IMAGE:-eclipse-temurin:21-jre-jammy}
    case "$role" in
        control-plane)
            (cd control-plane/console && npm ci --no-audit --no-fund && npm run build)
            (cd control-plane && mkdir -p target/local-linux && CGO_ENABLED=0 GOOS=linux go build -trimpath -o target/local-linux/control-plane ./cmd/control-plane)
            docker build -t "$tag" -f docker/Dockerfile.go-plane --build-arg BASE_IMAGE="${GO_BASE_IMAGE:-alpine:3.21}" .
            continue ;;
        tool-worker) base=${HANDS_BASE_IMAGE:-$base} ;;
        gateway|agent-service) ;;
        *) echo "Unknown service: $role" >&2; exit 2 ;;
    esac
    docker build -t "$tag" -f docker/Dockerfile.plane --build-arg BASE_IMAGE="$base" \
        --build-arg JAR_FILE="$folder/target/managed-agents-$role-$revision$suffix.jar" .
done
