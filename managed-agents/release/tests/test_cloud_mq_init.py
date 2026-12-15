# Copyright 2024-2026 the original author or authors. Apache-2.0.
import importlib.util
import json
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch

SOURCE = Path(__file__).resolve().parents[2] / 'deploy/managed-cloud-mq-init.py'
spec = importlib.util.spec_from_file_location('durable_cloud_mq', SOURCE)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)

class CloudMqTests(unittest.TestCase):
    def test_normal_dispatch_and_five_lite_parents_with_bound_groups(self):
        calls = []
        def execute(command, **kwargs):
            calls.append(command)
            action = command[2]
            if action.startswith('Get'):
                kind = 'Topic' if action == 'GetTopic' else 'ConsumerGroup'
                return subprocess.CompletedProcess(command, 1, json.dumps({'error_code':kind+'.NotFound'}), '')
            return subprocess.CompletedProcess(command, 0, json.dumps({'success':True}), '')
        with patch.dict('os.environ', {}, clear=True), patch.object(module.subprocess, 'run', side_effect=execute):
            module.initialize('fixture', 'cn-hangzhou')
        topics = [json.loads(c[c.index('--body')+1]) for c in calls if c[2]=='CreateTopic']
        groups = [json.loads(c[c.index('--body')+1]) for c in calls if c[2]=='CreateConsumerGroup']
        self.assertEqual(8, len(topics)); self.assertEqual(8, len(groups))
        kinds = {c[c.index('--topicName')+1]: json.loads(c[c.index('--body')+1])['messageType']
                 for c in calls if c[2]=='CreateTopic'}
        self.assertEqual('NORMAL', kinds.pop('managed-turn-ready'))
        self.assertEqual('NORMAL', kinds.pop('managed-platform-changes'))
        self.assertEqual('NORMAL', kinds.pop('managed-session-changes'))
        self.assertEqual(5, len(kinds))
        self.assertEqual({'LITE'}, set(kinds.values()))
        self.assertEqual({'Concurrently'}, {g['deliveryOrderType'] for g in groups})
        self.assertEqual({'DefaultRetryPolicy'}, {g['consumeRetryPolicy']['retryPolicy'] for g in groups})
        self.assertEqual(set(kinds), {g['topicName'] for g in groups if 'topicName' in g})
        unbound = [c[c.index('--consumerGroupId')+1] for c in calls
                   if c[2]=='CreateConsumerGroup' and 'topicName' not in json.loads(c[c.index('--body')+1])]
        self.assertEqual(['managed-turn-ready-runner', 'managed-platform-projection', 'managed-session-index'], unbound)
        selective = [g for g in groups if g['messageModel'] == 'LITE_SELECTIVE']
        self.assertEqual(['managed-turn-owner'], [g['topicName'] for g in selective])
        self.assertIs(selective[0]['exclusive'], False)
        clustering = [g for g in groups if g['messageModel'] == 'CLUSTERING']
        self.assertEqual(7, len(clustering))
        self.assertTrue(all('exclusive' not in g for g in clustering))

    def test_existing_incompatible_topic_is_never_reconfigured(self):
        def execute(command, **kwargs):
            self.assertEqual('GetTopic', command[2])
            return subprocess.CompletedProcess(command, 0, json.dumps({'success':True,'data':{'messageType':'FIFO'}}), '')
        with patch.object(module.subprocess, 'run', side_effect=execute):
            with self.assertRaisesRegex(RuntimeError, 'turn-ready must be NORMAL'):
                module.initialize('fixture', 'cn-hangzhou')
            with patch.object(module, 'channels', return_value=[('managed-turn-owner', 'managed-turn-owner', 'LITE')]):
                with self.assertRaisesRegex(RuntimeError, 'turn-owner must be LITE'):
                    module.initialize('fixture', 'cn-hangzhou')

if __name__ == '__main__': unittest.main()
