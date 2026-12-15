#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
# One isolated cluster for local development. Only the gRPC proxy is used by clients.
set -euo pipefail
export NAMESRV_ADDR=127.0.0.1:9876 MANAGED_MQ_NAMESRV=127.0.0.1:9876 MANAGED_MQ_CLUSTER=ManagedLocal
export HOME=/data
cd /data
cat > broker.conf <<CONF
brokerClusterName=ManagedLocal
brokerName=local-a
brokerId=0
namesrvAddr=$NAMESRV_ADDR
brokerIP1=127.0.0.1
listenPort=21911
autoCreateTopicEnable=false
autoCreateSubscriptionGroup=false
storePathRootDir=/data/store
enableLmq=true
enableMultiDispatch=true
mapedFileSizeCommitLog=16777216
CONF
cat > proxy.json <<'JSON'
{"proxyMode":"CLUSTER","rocketMQClusterName":"ManagedLocal","namesrvAddr":"127.0.0.1:9876",
 "grpcServerPort":19981,"remotingListenPort":19980,"enableProxyAutoRenew":true}
JSON
mq_java() {
    exec java -Xms64m -Xmx384m -XX:MaxDirectMemorySize=160m -XX:ActiveProcessorCount=4 \
        -Duser.home=/data -Drocketmq.home.dir=/rocketmq -cp '/rocketmq/conf:/rocketmq/lib/*' "$@"
}
wait_port() {
    for ((i=0;i<90;i++)); do
        if (echo >"/dev/tcp/127.0.0.1/$1") 2>/dev/null; then return; fi
        sleep 1
    done
    echo "RocketMQ port $1 did not open" >&2
    exit 1
}
mq_java org.apache.rocketmq.namesrv.NamesrvStartup &
wait_port 9876
mq_java org.apache.rocketmq.broker.BrokerStartup -c /data/broker.conf &
wait_port 21911
# Use the platform's topic setup script with the same distribution as the broker.
mkdir -p /tmp/local/bin
cat >/tmp/local/bin/mqadmin <<'ADMIN'
exec java -Xmx192m -XX:ActiveProcessorCount=2 -Duser.home=/data -Drocketmq.home.dir=/rocketmq \
    -cp '/rocketmq/conf:/rocketmq/lib/*' org.apache.rocketmq.tools.command.MQAdminStartup "$@"
ADMIN
# The broker port opens before NameServer sees the cluster. mqadmin can
# return exit code zero even when the registration is not visible yet.
ensure_heartbeat() {
    local response attempt
    for attempt in 1 2 3; do
        if response=$(sh /tmp/local/bin/mqadmin "$@" -n "$NAMESRV_ADDR" -c ManagedLocal 2>&1) &&
                grep -Eq 'create (topic|subscription group) to .* success[.]' <<<"$response"; then
            return 0
        fi
        sleep 2
    done
    echo "RocketMQ could not initialize the proxy heartbeat via $1" >&2
    return 1
}
ensure_heartbeat updateTopic -t DefaultHeartBeatSyncerTopic -r 1 -w 1
ensure_heartbeat updateSubGroup -g CID_DefaultHeartBeatSyncerTopic
ROCKETMQ_HOME=/tmp/local MANAGED_MQ_QUEUES=2 sh /init.sh
mq_java org.apache.rocketmq.proxy.ProxyStartup -pm CLUSTER -n "$NAMESRV_ADDR" -pc /data/proxy.json &
wait -n
exit 1
