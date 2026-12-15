#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
if [[ ${1:-} == --local ]]; then
    shift
    cd local
    if [[ ! -e .env && ( "${ROCKETMQ_DIST:-}" != /* || ! -f "${ROCKETMQ_DIST:-}/lib/rocketmq-proxy-5.5.1.jar" ) ]]; then
        echo 'Set ROCKETMQ_DIST to the absolute directory of the extracted RocketMQ 5.5.1 binary distribution.' >&2
        exit 2
    fi
    local_stack=true
else
    local_stack=false
fi
if [[ -e .env ]]; then
    echo '.env already exists; credentials and version were preserved.'
    exit 0
fi
if [[ $# != 2 || ! "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9.-]+)?$ || ! "$2" =~ ^[a-z0-9][a-z0-9./:_-]+$ ]]; then
    echo 'Usage: ./init-env.sh VERSION REGISTRY/NAMESPACE' >&2
    exit 2
fi
command -v openssl >/dev/null
umask 077
# Generate every value before creating the file; noclobber also protects concurrent starts.
pg=$(openssl rand -hex 24)
jwt=$(openssl rand -hex 32)
internal=$(openssl rand -hex 32)
vault=$(openssl rand -hex 32)
admin=$(openssl rand -hex 16)
hands=$(openssl rand -hex 32)
set -o noclobber
cat > .env <<ENV
IMAGE_REPOSITORY=$2
SERVICE_VERSION=$1
POSTGRES_PASSWORD=$pg
MANAGED_AGENTS_JWT_SECRET=$jwt
MANAGED_AGENTS_INTERNAL_TOKEN=$internal
MANAGED_AGENTS_VAULT_MASTER_KEY=$vault
MANAGED_AGENTS_HANDS_TOKEN=$hands
CONTROL_PLANE_BOOTSTRAP_ADMIN=admin
CONTROL_PLANE_BOOTSTRAP_PASSWORD=$admin
BIND_ADDRESS=127.0.0.1
GATEWAY_PORT=18080
MANAGED_AGENTS_OAUTH_PUBLIC_URL=http://localhost:18080
E2B_API_KEY=
ENV
if [[ $local_stack == true ]]; then
    cat >> .env <<ENV
ROCKETMQ_DIST=$ROCKETMQ_DIST
MANAGED_DURABLE_MQ_ENDPOINT=mq:19981
MANAGED_DURABLE_LOCAL_SANDBOX_ENABLED=true
MANAGED_MODEL_API_KEY=local-test
MANAGED_DURABLE_MODEL_BINDINGS='{"default":{"provider":"openai","id":"fixture","api":"openai-completions","credentialEnv":"MANAGED_MODEL_API_KEY","baseUrl":"http://model:8090/v1"},"fixture":{"provider":"openai","id":"fixture","api":"openai-completions","credentialEnv":"MANAGED_MODEL_API_KEY","baseUrl":"http://model:8090/v1"}}'
ENV
else
    platform_key=$(openssl rand -hex 32)
    hands_token=$(openssl rand -hex 32)
    cat >> .env <<ENV
MANAGED_AGENTS_RUNTIME_KEY=$platform_key
MANAGED_AGENTS_RUNTIME_HANDS_TOKEN=$hands_token
MANAGED_AGENTS_RUNTIME_URL=
MANAGED_DURABLE_MQ_ENDPOINT=
MANAGED_DURABLE_MODEL_BINDINGS=
MANAGED_MODEL_API_KEY=
MANAGED_DURABLE_LOCAL_SANDBOX_ENABLED=false
ENV
    echo 'Set the Runtime endpoint, RocketMQ 5 gRPC endpoint and model alias catalog in .env before startup.'
fi
echo 'Created .env (mode 600). Read CONTROL_PLANE_BOOTSTRAP_PASSWORD locally to sign in as admin.'
