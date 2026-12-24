#!/bin/sh
# Self-contained cluster. Never reuse the operator's active kubeconfig.
set -eu
cd "$(dirname "$0")/../../.."
umask 077
tmp=$(mktemp -d)
name="agentrt-$(node -p 'crypto.randomUUID().slice(0,8)')"
export KUBECONFIG="$tmp/kubeconfig"
cleanup() {
  if [ -n "${fwd:-}" ]; then kill "$fwd" 2>/dev/null || true; fi
  kind delete cluster --name "$name"
  rm -rf "$tmp"
}
trap cleanup EXIT
trap 'exit 1' INT TERM
node_image=${AGENTRT_KIND_IMAGE:-kindest/node@sha256:3489c7674813ba5d8b1a9977baea8a6e553784dab7b84759d1014dbd78f7ebd5}
multi="${AGENTRT_KIND_MULTINODE:-false}"
workers=1
cat > "$tmp/cluster.yaml" <<'YAML'
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
nodes:
- role: control-plane
YAML
if [ "$multi" = true ]; then
  echo '- role: worker' >> "$tmp/cluster.yaml"
  workers=0
fi
kind create cluster --config "$tmp/cluster.yaml" --name "$name" --image "$node_image" --kubeconfig "$KUBECONFIG" --wait 100s
test "$(kubectl config current-context)" = "kind-$name"
if [ "$multi" = true ]; then
  kubectl cordon "$name-worker"
  kubectl taint node "$name-control-plane" node-role.kubernetes.io/control-plane:NoSchedule-
  kubectl -n kube-system rollout restart deployment/coredns
  kubectl -n kube-system rollout status deployment/coredns --timeout=90s
fi
runtime="${AGENTRT_IMAGE_PREFIX:-agentrt}-runtime:0.1.0"
worker="${AGENTRT_IMAGE_PREFIX:-agentrt}-worker:0.1.0"
# Docker Desktop may cache only the local architecture of a multi-platform index.
platform="linux/$(docker image inspect "$runtime" --format '{{.Architecture}}')"
for image in "$runtime" "$worker" postgres:17-alpine; do
  docker image save --platform "$platform" -o "$tmp/image.tar" "$image"
  docker exec -i "$name-control-plane" ctr -n k8s.io images import --platform "$platform" - <"$tmp/image.tar"
  if [ "$multi" = true ] && [ "$image" = "$worker" ]; then
    docker exec -i "$name-worker" ctr -n k8s.io images import --platform "$platform" - <"$tmp/image.tar"
  fi
  rm -f "$tmp/image.tar"
done
cp -R examples "$tmp/examples"
(cd "$tmp" && JOB_URL=http://fixture:9401/jobs node "$OLDPWD/tools/runtime/config.mjs")
. "$tmp/.agentrt/local.env"
kubectl run db --image=postgres:17-alpine --env="POSTGRES_PASSWORD=$POSTGRES_PASSWORD" --port=5432 --expose
kubectl run fixture --image="$runtime" --env=FIXTURE_HOST=0.0.0.0 --port=9401 --expose --command -- node tests/runtime/e2e/fixture.mjs
kubectl create secret generic agentrt-runtime-env \
  --from-literal="DATABASE_URL=postgres://postgres:$POSTGRES_PASSWORD@db/postgres" \
  --from-literal="AGENTRT_PREVIEW_KEY=$(node -p 'crypto.randomUUID()')"
kubectl create secret generic agentrt-runtime-config --from-file="$tmp/.agentrt/config.json"
kubectl create secret generic agentrt-worker-env --from-literal="AGENTRT_TOKEN=$AGENTRT_WORKER_TOKEN" \
  --from-literal=OPENAI_BASE_URL=http://fixture:9401/v1 --from-literal=OPENAI_API_KEY=test --from-literal=AGENTRT_MODEL=fixture
kubectl wait pod/db pod/fixture --for=condition=Ready --timeout=90s
helm install test deploy/runtime/helm --set "images.runtime=$runtime,images.worker=$worker" \
  --set replicas.api=1,replicas.coordinator=1,replicas.worker="$workers" --wait --timeout 120s || {
  kubectl get pods
  kubectl logs deployment/test-coordinator --tail=10 || true
  exit 1
}
if [ "$multi" = true ]; then
  kubectl wait node/"$name-worker" --for=condition=Ready --timeout=90s
  kubectl uncordon "$name-worker"
  kubectl cordon "$name-control-plane"
  kubectl scale deployment/test-worker --replicas=1
  kubectl rollout status deployment/test-worker --timeout=90s
fi
kubectl port-forward svc/test-api :8100 --address=127.0.0.1 >"$tmp/forward" 2>&1 &
fwd=$!
i=0
until grep -q 'Forwarding from' "$tmp/forward"; do
  i=$((i+1)); test "$i" -lt 20 || exit 1
  sleep 1
done
endpoint=$(awk '/Forwarding from/ {print $3; exit}' "$tmp/forward")
AGENTRT_URL="http://$endpoint" AGENTRT_TOKEN="$AGENTRT_TOKEN" KIND_TEST_NAME="$name" AGENTRT_KIND_MULTINODE="$multi" node tests/runtime/deploy/cluster.mjs
