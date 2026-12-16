"""Regression checks for omissions missed by the initial naming audit."""
from pathlib import Path
import hashlib
import importlib.util
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location('renaming', Path(__file__).with_name('check-renaming.py'))
RENAMING = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RENAMING)


class NamingChecksTest(unittest.TestCase):
    def test_rejects_old_classpaths_in_csv_and_integration_scripts(self):
        for name in ['routes.csv', 'replicas.py', 'deployment.env.example']:
            with self.subTest(name=name):
                self.assertTrue(RENAMING.retired_issues(name, 'io/agentscope/builder/replica/ManagedReplicaModel.class'))

    def test_rejects_stale_options_configs_and_framework_misbranding(self):
        for text in ['--session-portal-url', '--hands-root', 'MANAGED_AGENTS_MANAGED_MQ_ENDPOINTS',
                     'managed-agents.managed.role', 'ManagedAgents Java 1.2',
                     'Managed Agents Java 1.2', '/v1/hands/environments', 'ASDP commands']:
            with self.subTest(text=text):
                self.assertTrue(RENAMING.retired_issues('active-source', text))

    def test_accepts_frozen_binary_storage_names_and_historical_logs(self):
        text = '''io.agentscope.harness.agent.HarnessAgent agentscope-java
/agentscope/health agentscope.protocol.v1 X-Builder-Internal-Token
builder_portal_session ma.hands_execution ma_brain_v3
/tmp/agentscope-service/old-build.log'''
        self.assertFalse(RENAMING.retired_issues('compatibility-source', text))

    def test_rejects_renamed_option_with_old_namespace_destination(self):
        broken = """import argparse
parser = argparse.ArgumentParser()
parser.add_argument('--replace-tool-workers', action='store_true')
arguments = parser.parse_args()
print(arguments.replace_tool_worker)
"""
        self.assertTrue(RENAMING.argparse_issues('fixture.py', broken))
        self.assertFalse(RENAMING.argparse_issues('fixture.py', broken.replace('arguments.replace_tool_worker)', 'arguments.replace_tool_workers)')))

    def test_rejects_sql_mutation_and_missing_migration(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'schema.sql'
            path.write_text('CREATE TABLE hands_execution (id int);\n')
            contracts = {'sql_sha256': {'schema.sql': hashlib.sha256(path.read_bytes()).hexdigest()}}
            self.assertFalse(RENAMING.contract_issues(root, contracts))
            path.write_text('CREATE TABLE tool_worker_execution (id int);\n')
            self.assertTrue(RENAMING.contract_issues(root, contracts))
            path.unlink()
            self.assertTrue(RENAMING.contract_issues(root, contracts))


if __name__ == '__main__':
    unittest.main()
