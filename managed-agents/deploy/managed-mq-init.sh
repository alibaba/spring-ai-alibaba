#!/usr/bin/env sh
# Copyright 2024-2026 the original author or authors.
# Licensed under the Apache License, Version 2.0.
set -eu
: "${ROCKETMQ_HOME:?Set the RocketMQ 5 installation directory}"
: "${MANAGED_MQ_NAMESRV:?Set NameServer address}"
: "${MANAGED_MQ_CLUSTER:?Set Broker cluster name}"
namespace=${MANAGED_DURABLE_MQ_NAMESPACE:-managed}
case "$namespace" in *[!a-zA-Z0-9_-]*) echo 'Invalid Durable MQ namespace' >&2; exit 2;; esac
queues=${MANAGED_MQ_QUEUES:-8}
for number in "$queues"; do
  case "$number" in ''|*[!0-9]*) echo 'Queue count must be positive integers' >&2; exit 2;; esac
  [ "$number" -gt 0 ] || { echo 'Queue count must be positive integers' >&2; exit 2; }
done
admin="$ROCKETMQ_HOME/bin/mqadmin"
admin_command() {
  case "$1" in
    updateTopic) expected='create topic to';;
    updateSubGroup) expected='create subscription group to';;
    *) printf '%s\n' 'Unsupported MQ initialization command' >&2; return 2;;
  esac
  attempt=1
  while [ "$attempt" -le 3 ]; do
    confirmed=false
    if response=$(sh "$admin" "$@" 2>&1); then
      case "$response" in
        *'SubCommandException:'*|*'[error]'*|*'Exception in thread'*) ;;
        *"$expected"*' success.'*) confirmed=true;;
      esac
    fi
    if [ "$confirmed" = true ]; then
      printf '%s\n' "$response" | grep -F "$expected"
      return 0
    fi
    printf '%s\n' "$response"
    [ "$attempt" -ge 3 ] || sleep 1
    attempt=$((attempt + 1))
  done
  printf '%s\n' 'MQ resource initialization was not confirmed' >&2
  return 1
}
for channel in turn-ready turn-signal turn-owner hands-commands hands-controls hands-updates platform-changes session-changes; do
  topic=$namespace-$channel
  case "$channel" in
    session-changes) group=$namespace-session-index;;
    platform-changes) group=$namespace-platform-projection;;
    turn-ready) group=$namespace-turn-ready-runner;;
    turn-signal) group=$namespace-turn-signal;;
    turn-owner) group=$namespace-turn-owner;;
    hands-commands) group=$namespace-hands-worker;;
    hands-controls) group=$namespace-hands-worker-controls;;
    hands-updates) group=$namespace-hands-brain;;
  esac
  if [ "$channel" = turn-ready ] || [ "$channel" = platform-changes ] || [ "$channel" = session-changes ]; then
    admin_command updateTopic -n "$MANAGED_MQ_NAMESRV" -c "$MANAGED_MQ_CLUSTER" -t "$topic" -r "$queues" -w "$queues" -a '+message.type=NORMAL'
    admin_command updateSubGroup -n "$MANAGED_MQ_NAMESRV" -c "$MANAGED_MQ_CLUSTER" -g "$group" -o true -m true
    continue
  fi
  attributes="+lite.bind.topic=$topic,+lite.sub.model=Shared"
  # RocketMQ treats the presence of lite.sub.wildcard as enabling wildcard delivery.
  [ "$channel" = turn-owner ] || attributes="$attributes,+lite.sub.wildcard=true"
  admin_command updateTopic -n "$MANAGED_MQ_NAMESRV" -c "$MANAGED_MQ_CLUSTER" -t "$topic" -r "$queues" -w "$queues" -a '+message.type=LITE'
  admin_command updateSubGroup -n "$MANAGED_MQ_NAMESRV" -c "$MANAGED_MQ_CLUSTER" -g "$group" -o true -m true \
    --attributes "$attributes"
done
