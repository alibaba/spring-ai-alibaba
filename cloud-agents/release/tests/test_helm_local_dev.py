# Copyright 2024-2026 the original author or authors. Apache-2.0.
from pathlib import Path
import shutil
import subprocess
import unittest
import yaml

CHART = Path(__file__).resolve().parents[2] / 'helm/managed-agents'

@unittest.skipUnless(shutil.which('helm'), 'helm is required')
class DurableHelmTests(unittest.TestCase):
    def render(self, *settings, success=True):
        command = ['helm', 'template', 'test', str(CHART)]
        for setting in ['imageRepository=fixture', 'schema.existingSecret=migration',
                        'control-plane.existingSecret=control', 'agent-service.existingSecret=service',
                        'tool-worker.existingSecret=hands', *settings]:
            command += ['--set', setting]
        result = subprocess.run(command, capture_output=True, text=True)
        if not success:
            self.assertNotEqual(0, result.returncode)
            return result.stderr
        self.assertEqual(0, result.returncode, result.stderr)
        return [value for value in yaml.safe_load_all(result.stdout) if value]

    def test_runtime_dispatch_is_embedded_and_workers_use_the_same_namespace(self):
        settings = ['piWorker.enabled=true', 'piWorker.image=fixture/worker:1', 'piWorker.existingSecret=pi',
                    'durable.mqNamespace=tenant1', 'durable.mqTls=true']
        resources = self.render(*settings)
        pods={r['metadata']['name'].removeprefix('test-managed-agents-'):r['spec']['template']['spec']['containers'][0]
              for r in resources if r['kind']=='Deployment'}
        self.assertNotIn('dispatch', pods)
        for role in ['pi-worker','tool-worker']:
            env={e['name']:e['value'] for e in pods[role]['env']}
            self.assertEqual('tenant1',env['MANAGED_DURABLE_MQ_NAMESPACE' if role=='tool-worker' else 'AGENTRT_MQ_NAMESPACE'])
            self.assertEqual('rocketmq',env['AGENTRT_DISPATCH'])

    def test_roles_use_only_their_own_credentials_and_actual_ports(self):
        resources = self.render()
        deployments = {r['metadata']['name'].removeprefix('test-managed-agents-'): r for r in resources if r['kind'] == 'Deployment'}
        self.assertEqual(set(deployments), {'gateway', 'control-plane', 'agent-service', 'tool-worker'})
        for role, deployment in deployments.items():
            container = deployment['spec']['template']['spec']['containers'][0]
            env = {row['name']: row['value'] for row in container['env']}
            self.assertFalse(any('RUNTIME_MQ' in key or 'REDIS' in key for key in env))
            if role == 'gateway':
                self.assertNotIn('envFrom', container)
                self.assertNotIn('volumeMounts', container)
                self.assertEqual(container['ports'], [{'name':'http', 'containerPort':18080}])
                self.assertEqual(env, {
                    'MANAGED_AGENTS_GATEWAY_PORT': '18080',
                    'MANAGED_AGENTS_CONTROL_URL': 'http://test-managed-agents-control-plane:8080',
                    'MANAGED_AGENTS_AGENT_SERVICE_URL': 'http://test-managed-agents-agent-service:8084',
                    'MANAGED_AGENTS_USER_FILES_ENABLED': 'true',
                })
            if role == 'agent-service':
                self.assertEqual(container['envFrom'], [{'secretRef': {'name':'service'}}])
                self.assertEqual('pi', env['MANAGED_AGENTS_RUNTIME_HARNESS'])
                self.assertEqual('pi', env['MANAGED_AGENTS_RUNTIME_HARNESSES'])
                self.assertEqual('managed', env['MANAGED_DURABLE_MQ_NAMESPACE'])
                self.assertEqual(container['ports'][0]['containerPort'], 8084)
                self.assertIn('MANAGED_DURABLE_BRAIN_PARALLELISM', env)
                self.assertIn('MANAGED_DURABLE_MQ_RECEIVE_WAIT_MS', env)
            if role == 'control-plane': self.assertEqual(env['CONTROL_PLANE_SEED_USERS'], 'false')
            if role == 'control-plane':
                self.assertEqual(env['CONTROL_PLANE_PUBLIC_BIND'], ':8080')
                self.assertEqual(env['CONTROL_PLANE_HTTP_BIND'], ':8081')
                self.assertEqual(container['ports'][1], {'name': 'public', 'containerPort': 8080})
            if role == 'agent-service': self.assertEqual(container['ports'][1]['containerPort'], 9084)
        jobs = [r for r in resources if r['kind'] == 'Job']
        self.assertEqual(2, len(jobs))
        java_job = next(r for r in jobs if r['metadata']['name'].endswith('agent-service'))
        self.assertIn('-Dloader.main=io.ma.managed.server.durable.ManagedSchemaMain', java_job['spec']['template']['spec']['containers'][0]['command'])

    def test_admission_can_pause_without_replacing_the_workers(self):
        self.assertIn("managedAdmission", self.render("managedAdmission=offload", success=False))
        resources = self.render("managedAdmission=drain")
        service = next(r for r in resources if r['kind'] == 'Deployment' and r['metadata']['name'].endswith('agent-service'))
        env = service['spec']['template']['spec']['containers'][0]['env']
        self.assertEqual('drain', next(e['value'] for e in env if e['name']=='MANAGED_AGENTS_RUNTIME_ADMISSION'))

    def test_managed_pi_has_its_own_token_and_no_harness_selection(self):
        args = ['piWorker.enabled=true', 'piWorker.image=fixture/worker:1']
        self.assertIn('dedicated Secret', self.render(*args, 'piWorker.existingSecret=service', success=False))
        resources = self.render(*args, 'piWorker.existingSecret=pi')
        worker = next(r for r in resources if r['kind'] == 'Deployment' and r['metadata']['name'].endswith('pi-worker'))
        self.assertEqual(2, worker['spec']['replicas'])
        container = worker['spec']['template']['spec']['containers'][0]
        self.assertEqual([{'secretRef': {'name':'pi'}}], container['envFrom'])
        self.assertIn("VERSION !== '1.10.0'", container['command'][-1])
        self.assertEqual('pi', next(e['value'] for e in container['env'] if e['name']=='AGENTRT_HARNESSES'))

    def test_local_hands_requires_a_shared_retained_volume(self):
        resources = self.render('allowLocalEnvironment=true')
        volume = next(r for r in resources if r['kind'] == 'PersistentVolumeClaim' and r['metadata']['name'].endswith('sandboxes'))
        self.assertEqual(['ReadWriteMany'], volume['spec']['accessModes'])
        self.assertEqual('keep', volume['metadata']['annotations']['helm.sh/resource-policy'])
        hands = next(r for r in resources if r['kind'] == 'Deployment' and r['metadata']['name'].endswith('tool-worker'))
        self.assertEqual('/data/sandboxes', hands['spec']['template']['spec']['containers'][0]['volumeMounts'][0]['mountPath'])

    def test_schema_only_does_not_start_workers_and_owner_secrets_cannot_leak(self):
        self.assertEqual({'Job'}, {r['kind'] for r in self.render('schema.only=true')})
        self.assertIn('migration credentials', self.render('agent-service.existingSecret=migration', success=False))

    def test_file_objects_are_shared_by_durable_roles(self):
        resources = self.render('durable.objects=file', 'persistence.objects.existingClaim=shared-objects')
        for role in ['agent-service', 'tool-worker']:
            pod = next(r for r in resources if r['kind'] == 'Deployment' and r['metadata']['name'].endswith(role))['spec']['template']['spec']
            mounts = pod['containers'][0].get('volumeMounts', [])
            objects = [m for m in mounts if m['name'] == 'objects']
            self.assertEqual(len(objects), 1)
            if objects:
                self.assertEqual('/data/objects', objects[0]['mountPath'])
                self.assertEqual('shared-objects', next(v for v in pod['volumes'] if v['name'] == 'objects')['persistentVolumeClaim']['claimName'])
        self.assertIn('ReadWriteMany', self.render('persistence.workspaces.accessModes[0]=ReadWriteOnce', success=False))

    def test_worker_image_override_and_shutdown(self):
        resources = self.render('tool-worker.image=fixture/worker@sha256:abc')
        for dep in [r for r in resources if r['kind'] == 'Deployment']:
            pod = dep['spec']['template']['spec']; container = pod['containers'][0]
            self.assertEqual(0, dep['spec']['strategy']['rollingUpdate']['maxUnavailable'])
            self.assertEqual(45, pod['terminationGracePeriodSeconds'])
            if container['name'] == 'agent-service':
                self.assertEqual(['sh', '-c', 'sleep 10'], container['lifecycle']['preStop']['exec']['command'])
            if container['name'] == 'tool-worker': self.assertEqual('fixture/worker@sha256:abc', container['image'])

    def test_external_service_only_selects_public_listener(self):
        resources = self.render('service.type=LoadBalancer', 'ingress.enabled=true', 'ingress.host=console.example.org')
        services = {r['metadata']['name']: r['spec'] for r in resources if r['kind']=='Service'}
        public = services.pop('test-managed-agents-public')
        self.assertEqual(public['type'], 'LoadBalancer')
        self.assertEqual(public['selector']['app.kubernetes.io/component'], 'gateway')
        self.assertEqual(public['ports'], [{'name':'http', 'port':8080, 'targetPort':'http'}])
        self.assertEqual(services['test-managed-agents-control-plane']['ports'], [
            {'name':'http', 'port':8081, 'targetPort':'http'}, {'name':'public', 'port':8080, 'targetPort':'public'}])
        self.assertTrue(all(s['type']=='ClusterIP' for s in services.values()))
        ingress = next(r['spec'] for r in resources if r['kind']=='Ingress')
        self.assertEqual(ingress['rules'][0]['http']['paths'][0]['backend']['service']['name'], 'test-managed-agents-public')

    def test_single_replica_with_an_existing_disk_can_use_recreate(self):
        resources = self.render('tool-worker.strategy.type=Recreate', 'tool-worker.replicas=1')
        worker = next(r for r in resources if r['kind'] == 'Deployment'
                      and r['metadata']['name'].endswith('tool-worker'))
        self.assertEqual({'type': 'Recreate'}, worker['spec']['strategy'])

    def test_compose_publishes_only_public_listener_and_limits_model_credentials(self):
        compose = yaml.safe_load((CHART.parents[1] / 'deploy/compose.yaml').read_text())
        for name, service in compose['services'].items():
            self.assertNotIn('build', service)
            if name != 'gateway': self.assertNotIn('ports', service)
        gateway = compose['services']['gateway']
        env = gateway['environment']
        self.assertEqual(env['MANAGED_AGENTS_CONTROL_URL'], 'http://control-plane:8080')
        self.assertEqual(env['MANAGED_AGENTS_AGENT_SERVICE_URL'], 'http://agent-service:8084')
        self.assertEqual(set(env), {'MANAGED_AGENTS_CONTROL_URL', 'MANAGED_AGENTS_AGENT_SERVICE_URL',
                                    'MANAGED_AGENTS_GATEWAY_PORT', 'MANAGED_AGENTS_USER_FILES_ENABLED'})
        public = gateway['ports']
        self.assertEqual(len(public), 1)
        # Upgrades must keep the host port even when the original .env still defines GATEWAY_PORT.
        self.assertEqual(public[0], '${BIND_ADDRESS:-127.0.0.1}:${CONTROL_PLANE_PUBLIC_PORT:-${GATEWAY_PORT:-18080}}:18080')
        self.assertNotIn('agent-harness-runtime', compose['services'])
        service = compose['services']['agent-service']['environment']
        for key in ('MANAGED_DURABLE_JDBC_URL', 'MANAGED_DURABLE_MQ_NAMESPACE',
                    'MANAGED_DURABLE_MODEL_BINDINGS', 'MANAGED_AGENTS_RUNTIME_KEY'):
            self.assertIn(key, service)
        for name, spec in compose['services'].items():
            env = spec.get('environment', {})
            self.assertNotIn('MANAGED_AGENTS_BRAIN_TOKEN', env)
            self.assertNotIn('MANAGED_MODEL_API_KEY', env)
        overlay = yaml.safe_load((CHART.parents[1] / 'deploy/runtime.yaml').read_text())['services']
        self.assertIn('"harnesses":["pi"]', overlay['runtime']['environment']['AGENTRT_CONFIG_JSON'])
        worker = overlay['agent-worker']
        self.assertEqual(2, worker['deploy']['replicas'])
        self.assertEqual('pi', worker['environment']['AGENTRT_HARNESSES'])
        self.assertIn('MANAGED_MODEL_API_KEY', worker['environment']['OPENAI_API_KEY'])
        self.assertIn("VERSION !== '1.10.0'", worker['command'][-1])
        self.assertEqual({'schema-control', 'schema-durable'}, {key for key in compose['services'] if key.startswith('schema-')})

if __name__ == '__main__': unittest.main()
