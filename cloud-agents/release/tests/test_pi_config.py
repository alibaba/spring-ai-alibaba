# Copyright 2024-2026 the original author or authors. Apache-2.0.
from hashlib import sha256
import json
from pathlib import Path
import shutil
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[3]


@unittest.skipUnless(shutil.which('node'), 'node is required')
class PiDeploymentTests(unittest.TestCase):
    def setUp(self):
        model = dict(provider='openai', api='openai-completions', id='fixture',
                     baseUrl='http://model/v1', credentialEnv='MANAGED_MODEL_KEY')
        route = sha256('\0'.join(model.values()).encode()).hexdigest()
        self.tokens = {
            'worker': dict(kind='worker', subject='pool', tenant='t',
                           harnesses=['pi'], modelRoutes=[route]),
            'hands': dict(kind='hands', subject='tools', tenant='t', target='tools')
        }
        self.platform = dict(MANAGED_AGENTS_RUNTIME_KEY='x' * 32, MANAGED_AGENTS_RUNTIME_HARNESS='pi',
                             MANAGED_AGENTS_RUNTIME_HARNESSES='pi', MANAGED_AGENTS_RUNTIME_HANDS='tools',
                             MANAGED_DURABLE_MODEL_BINDINGS=json.dumps({'default': model}))
        self.worker = dict(AGENTRT_TOKEN='worker', AGENTRT_HARNESS='pi', AGENTRT_HARNESSES='pi', AGENTRT_MODEL='fixture',
                           OPENAI_BASE_URL=model['baseUrl'], OPENAI_API_KEY='never-print-secret')

        self.runtime = {}
        self.hands = {'MANAGED_AGENTS_RUNTIME_HANDS_TOKEN': 'hands'}

    def check(self, ok):
        config = {'services': {
            'agent-service': {'environment': self.platform},
            'runtime': {'environment': dict(self.runtime, AGENTRT_PLATFORM_KEY='x' * 32, AGENTRT_CONFIG_JSON=json.dumps({'tokens': self.tokens}))},
            'tool-worker': {'environment': self.hands},
            'agent-worker': {'environment': self.worker, 'deploy': {'replicas': 2}},
        }}
        result = subprocess.run([str(ROOT / 'tools/managed-native.sh'), 'check-pi-config', '--stdin'],
                                text=True, capture_output=True, input=json.dumps(config))
        self.assertNotIn('never-print-secret', result.stdout + result.stderr)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        return result.stdout

    def test_pi_only_with_matching_routes(self):
        self.assertEqual(json.loads(self.check(True))['replicas'], 2)
        self.platform['MANAGED_AGENTS_RUNTIME_ADMISSION'] = 'drain'
        self.assertEqual(json.loads(self.check(True))['admission'], 'drain')
        self.tokens['worker']['harnesses'].append('typescript')
        self.check(False)

    def test_model_credentials_and_route(self):
        self.platform['OPENAI_API_KEY'] = self.worker['OPENAI_API_KEY']
        self.check(False)
        del self.platform['OPENAI_API_KEY']
        self.worker['AGENTRT_MODEL'] = 'other'
        self.check(False)

    def test_wrong_tenant_and_harness(self):
        self.tokens['hands']['tenant'] = 'another'
        self.check(False)
        self.tokens['hands']['tenant'] = 't'
        self.worker['AGENTRT_HARNESSES'] = 'pi,codex'
        self.check(False)

    def test_isolated_legacy_worker_cannot_claim_from_managed_tenant(self):
        self.tokens['legacy'] = dict(kind='worker', subject='old', tenant='elsewhere', harnesses=['codex'])
        self.check(True)
        self.tokens['legacy']['tenant'] = 't'
        self.check(False)

    def test_rejects_inline_model_secret_or_unsupported_alias(self):
        catalog = json.loads(self.platform['MANAGED_DURABLE_MODEL_BINDINGS'])
        catalog['default']['apiKey'] = 'never-print-secret'
        self.platform['MANAGED_DURABLE_MODEL_BINDINGS'] = json.dumps(catalog)
        self.check(False)
        del catalog['default']['apiKey']
        catalog['other'] = dict(catalog['default'], api='openai-responses')
        self.platform['MANAGED_DURABLE_MODEL_BINDINGS'] = json.dumps(catalog)
        self.check(False)

    def test_runtime_and_workers_share_broker_without_a_relay(self):
        for role in self.tokens.values():
            role['dispatch'] = 'rocketmq'
        self.runtime.update(AGENTRT_DISPATCH='rocketmq', AGENTRT_ROCKETMQ='mq:19981',
                            AGENTRT_MQ_NAMESPACE='cloud', AGENTRT_ROCKETMQ_TLS='true')
        self.worker.update(self.runtime)
        self.hands.update(AGENTRT_DISPATCH='rocketmq', MANAGED_DURABLE_MQ_ENDPOINT='mq:19981',
                          MANAGED_DURABLE_MQ_NAMESPACE='cloud', MANAGED_DURABLE_MQ_TLS='true')
        self.check(True)
        for key in ('AGENTRT_MQ_NAMESPACE', 'AGENTRT_ROCKETMQ', 'AGENTRT_ROCKETMQ_TLS'):
            self.runtime[key] = 'other'
            self.check(False)
            self.runtime[key] = self.worker[key]

    def test_rejects_bad_json_without_logging_values(self):
        self.platform['MANAGED_DURABLE_MODEL_BINDINGS'] = 'never-print-secret'
        self.check(False)
