# Copyright 2024-2026 the original author or authors.
# Licensed under the Apache License, Version 2.0.

import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest



SERVICE = Path(__file__).resolve().parents[2]


class ManagedMqInitializationTests(unittest.TestCase):
    def initialize(self, failure):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            admin = root / 'bin/mqadmin'
            admin.parent.mkdir()
            admin.write_text('''#!/bin/sh
set -eu
count=0
[ ! -f "$FIXTURE_COUNT" ] || count=$(cat "$FIXTURE_COUNT")
count=$((count + 1))
printf '%s\n' "$count" > "$FIXTURE_COUNT"
printf '%s\n' "$*" >> "$FIXTURE_CALLS"
if [ "$FIXTURE_FAILURE" = always ] || { [ "$FIXTURE_FAILURE" = once ] && [ "$count" = 1 ]; }; then
  printf '%s\n' '[error]NameServer request timed out'
  # mqadmin can misleadingly exit successfully after reporting an error.
  exit 0
fi
if [ "$FIXTURE_FAILURE" = mixed ]; then
  printf '%s\n' 'create topic to broker:10911 success.' '[error]Second broker unavailable'
  exit 0
fi
case "$1" in
  updateTopic) printf '%s\n' 'create topic to broker:10911 success.';;
  updateSubGroup) printf '%s\n' 'create subscription group to broker:10911 success.';;
  *) exit 2;;
esac
''')
            calls = root / 'calls'
            env = dict(os.environ, ROCKETMQ_HOME=str(root),
                       MANAGED_MQ_NAMESRV='namesrv:9876', MANAGED_MQ_CLUSTER='test',
                       FIXTURE_COUNT=str(root / 'count'), FIXTURE_CALLS=str(calls),
                       FIXTURE_FAILURE=failure)
            # Verify defaults independently of the developer's configured resources.
            env = {key: value for key, value in env.items()
                   if not key.startswith('MANAGED_DURABLE_')}
            result = subprocess.run(['sh', str(SERVICE / 'deploy/managed-mq-init.sh')],
                                    env=env, capture_output=True, text=True, timeout=30)
            return result, [shlex.split(line) for line in calls.read_text().splitlines()]

    def test_error_with_zero_exit_is_retried_before_provisioning_normal_and_lite_channels(self):
        result, calls = self.initialize('once')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(len(calls), 17)
        self.assertEqual(calls[0], calls[1])
        topics = {call[call.index('-t') + 1] for call in calls if call[0] == 'updateTopic'}
        self.assertEqual(topics, {'managed-turn-ready', 'managed-turn-signal', 'managed-turn-owner', 'managed-hands-commands', 'managed-hands-controls', 'managed-hands-updates', 'managed-platform-changes', 'managed-session-changes'})
        groups = {call[call.index('-g') + 1] for call in calls if call[0] == 'updateSubGroup'}
        self.assertEqual(groups, {'managed-turn-ready-runner', 'managed-turn-signal', 'managed-turn-owner', 'managed-hands-worker', 'managed-hands-worker-controls', 'managed-hands-brain', 'managed-platform-projection', 'managed-session-index'})
        for call in calls:
            if call[0] == 'updateTopic':
                self.assertIn('+message.type=NORMAL' if 'managed-turn-ready' in call or 'managed-platform-changes' in call or 'managed-session-changes' in call else '+message.type=LITE', call)

            if call[0] == 'updateSubGroup':
                if 'managed-turn-ready-runner' in call or 'managed-platform-projection' in call or 'managed-session-index' in call:
                    self.assertNotIn('--attributes', call)
                    continue
                attrs = call[call.index('--attributes') + 1]
                self.assertIn('+lite.sub.model=Shared', attrs)
                if 'managed-turn-owner' in call:
                    self.assertNotIn('lite.sub.wildcard', attrs)
                else:
                    self.assertIn('+lite.sub.wildcard=true', attrs)

    def test_persistent_error_with_zero_exit_stops_after_three_attempts(self):
        result, calls = self.initialize('always')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(calls), 3)
        self.assertIn('initialization was not confirmed', result.stderr)

    def test_partial_cluster_success_does_not_mask_an_error(self):
        result, calls = self.initialize('mixed')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(calls), 3)


if __name__ == '__main__':
    unittest.main()
