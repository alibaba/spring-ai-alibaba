#!/bin/sh
# Disposable RocketMQ 5 verification. Keep the TCP endpoint on loopback.
set -eu
cd "$(dirname "$0")/../../.."
mkdir -p .artifacts
name="agentrt-rocket-$$"
image=${MQ_IMAGE:-apache/rocketmq:5.3.3}
finish(){
 docker rm -fv "$name-broker" "$name-ns" >/dev/null 2>&1 || :
 docker network rm "$name" >/dev/null 2>&1 || :
}
docker network create "$name" >/dev/null
trap finish EXIT INT TERM
docker run --rm --name "$name-ns" --network "$name" -e 'JAVA_OPT_EXT=-Xms128m -Xmx128m -Xmn64m' -d "$image" sh mqnamesrv >/dev/null
docker run --name "$name-broker" --network "$name" -e "NAMESRV_ADDR=$name-ns:9876" \
 -e 'JAVA_OPT_EXT=-Xms384m -Xmx384m -Xmn128m -XX:MaxDirectMemorySize=256m -XX:ActiveProcessorCount=2' \
 -p 127.0.0.1:8081:8081 -d "$image" sh -c 'echo "brokerIP1=127.0.0.1" > /tmp/local.conf; exec sh mqbroker -c /tmp/local.conf --enable-proxy' >/dev/null
for i in $(seq 1 50); do
 if docker logs "$name-broker" 2>&1 |grep -Eqi 'proxy.*(boot|startup) success'; then break; fi
 if [ "$i" = 50 ]; then docker logs --tail 36 "$name-broker"; exit 1; fi
 sleep 2
done
for i in $(seq 1 20); do
 result=$(docker exec -e 'JAVA_OPT_EXT=-Xms64m -Xmx128m -Xmn32m' "$name-broker" sh mqadmin updateTopic -n "$name-ns:9876" -c DefaultCluster -t DurableHints 2>&1 || :)
 if echo "$result" | grep -q "create topic to .* success"; then break; fi
 if [ "$i" = 20 ]; then echo "$result"; exit 1; fi
 sleep 2
done
sleep 3
export AGENTRT_ROCKETMQ=$(docker port "$name-broker" 8081/tcp |head -1)
AGENTRT_TEST_BROKER="$name-broker" node --test tests/runtime/deploy/relay.mjs
