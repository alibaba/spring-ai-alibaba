#!/usr/bin/env python3
"""Check package names, executable references, route declarations and protocol bindings."""
from pathlib import Path
import ast
import csv
import hashlib
import importlib.util
import json
import re
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
SERVICE = ROOT / 'managed-agents'
GROUP = 'io.ma.managed'
MODULE = 'github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2'
NS = {'m': 'http://maven.apache.org/POM/4.0.0'}
SKIP = {'target', 'node_modules', 'ui', 'data', '.venv', '__pycache__', 'dist', 'bin',
        '.pytest_cache', 'test-results', 'playwright-report'}
TEXT_SUFFIXES = {'.java', '.go', '.ts', '.tsx', '.py', '.xml', '.yaml', '.yml', '.md',
                 '.sh', '.json', '.proto', '.csv', '.html', '.mjs', '.example', '.in', '.txt'}
RETIRED = [
    r'io[./]agentscope[./](?:builder|service[./]client)\b',
    r'io[./]ma[./]managed[./]server[./](?:portal|hands)\b',
    r'agentscope-service/', r'service-(?:session-portal|dataplane|hands)\b',
    r'AgentScope Service', r'\binternal/runtimeportal\b',
    r'MANAGED_AGENTS_MANAGED_', r'managed-agents\.managed\b',
    r'MANAGED_PORTAL_TEST_', r'MANAGED_HANDS_', r'(?<!AGENT_SERVICE_)PORTAL_SSE_TEST_DATABASE_URI',
    r'--(?:session-portal-url|portal-port|hands-root|replace-brains|replace-hands)\b',
    r'\b(?:PortalSession|PortalRuntime)\w*',
    r'/v1/hands\b', r'/api/hands\b', r'hands-stats\b',
    r'\bASDP\b', r'\btest_asdp_', r'\bManaged\s?Agents Java \d',
    r'KUBEMANAGED_AGENTS_ASSETS', r'ToolWorkerhake', r'\bclaw_token\b', r'\bCLAW_(?:JWT_SECRET|MODEL_NAME)\b',
    r'managed-agents\.runtime\.(?:hands|brain)\b',
]
OLD_CACHES = ['managed-agents/control-plane/bin/as',
              'managed-agents/control-plane/bin/service-controlplane',
              'managed-agents/control-plane/bin/agentscope-runtime-host',
              'managed-agents/control-plane/sdk/python/agentscope_service_sdk.egg-info']


def retired_issues(name, content):
    """The allowlist covers historical log evidence, never active package or config paths."""
    if name.endswith('agent-service-implementation-status.md'):
        content = re.sub(r'--(?:exercise-platform-hands|exercise-hands-recovery)', '', content)
    content = re.sub(r'/tmp/agentscope[^\s`"\x27,，、）)]+', '', content)
    return [f'{name}:{content.count(chr(10), 0, match.start()) + 1}: retired owned name {match.group()}'
            for pattern in RETIRED for match in re.finditer(pattern, content)]


def argparse_issues(name, content):
    """Catch renamed option/Namespace mismatches without starting integration infrastructure."""
    tree = ast.parse(content)
    scopes = [tree, *[node for node in ast.walk(tree) if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef))]]
    errors = []

    def local_nodes(scope):
        for node in ast.iter_child_nodes(scope):
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef, ast.Lambda)):
                continue
            yield node
            yield from local_nodes(node)

    for scope in scopes:
        nodes = list(local_nodes(scope))
        options, parsers, dynamic = {'help'}, set(), False
        for node in nodes:
            if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Attribute):
                continue
            if node.func.attr == 'add_argument':
                if not isinstance(node.func.value, ast.Name):
                    continue
                parsers.add(node.func.value.id)
                arguments = [arg.value for arg in node.args if isinstance(arg, ast.Constant) and isinstance(arg.value, str)]
                if len(arguments) != len(node.args) or not arguments:
                    dynamic = True
                    continue
                explicit = next((kw.value.value for kw in node.keywords if kw.arg == 'dest' and isinstance(kw.value, ast.Constant)), None)
                flag = next((arg for arg in arguments if arg.startswith('--')), arguments[0])
                options.add(explicit or flag.lstrip('-').replace('-', '_'))
            elif node.func.attr in {'add_subparsers', 'set_defaults'}:
                for keyword in node.keywords:
                    if keyword.arg == 'dest' and isinstance(keyword.value, ast.Constant):
                        options.add(keyword.value.value)
                    elif node.func.attr == 'set_defaults':
                        options.add(keyword.arg)
        if dynamic:
            continue
        namespaces = set()
        for node in nodes:
            if isinstance(node, ast.Assign) and isinstance(node.value, ast.Call):
                call = node.value.func
                if isinstance(call, ast.Attribute) and call.attr == 'parse_args' and isinstance(call.value, ast.Name) and call.value.id in parsers:
                    namespaces.update(target.id for target in node.targets if isinstance(target, ast.Name))
        assigned = {node.attr for node in nodes if isinstance(node, ast.Attribute) and isinstance(node.ctx, ast.Store)}
        for node in nodes:
            if isinstance(node, ast.Attribute) and isinstance(node.ctx, ast.Load) and isinstance(node.value, ast.Name) and node.value.id in namespaces:
                if node.attr not in options | assigned and not node.attr.startswith('_'):
                    errors.append(f'{name}:{node.lineno}: option namespace references undeclared destination {node.attr}')
    return errors


def contract_issues(root, contracts):
    errors = []
    for name, expected in contracts['sql_sha256'].items():
        path = root / name
        if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != expected:
            errors.append(f'{name}: frozen SQL/migration contents changed')
    return errors


def active_files():
    names = subprocess.check_output(['git', 'ls-files', '-co', '--exclude-standard', '-z'], cwd=ROOT).decode().split('\0')
    return [ROOT / name for name in sorted(set(filter(None, names)))
            if name.startswith('managed-agents/') and not name.startswith('managed-agents/build-support/') and not any(part in (SKIP - {'ui'}) for part in Path(name).parts)
            and not name.startswith('managed-agents/control-plane/ui/')
            and not any(part.endswith('.egg-info') for part in Path(name).parts)]


def check():
    errors = []
    for pom in [ROOT / 'pom.xml', SERVICE / 'pom.xml', *SERVICE.glob('*/pom.xml')]:
        project = ET.parse(pom).getroot()
        if project.findtext('m:groupId', GROUP, NS) != GROUP:
            errors.append(f'{pom}: owned group differs')
        for module in project.findall('m:modules/m:module', NS):
            if not (pom.parent / module.text / 'pom.xml').is_file():
                errors.append(f'{pom}: missing module {module.text}')
        for dep in project.findall('.//m:dependency', NS):
            artifact = dep.findtext('m:artifactId', '', NS)
            group = dep.findtext('m:groupId', '', NS)
            if artifact.startswith('agentscope-') and group != 'io.agentscope':
                errors.append(f'{pom}: external binary coordinate changed: {artifact}')
        main = project.findtext('.//m:mainClass', '', NS)
        if main.startswith(GROUP) and not (pom.parent / 'src/main/java' / (main.replace('.', '/') + '.java')).is_file():
            errors.append(f'{pom}: missing application entry point {main}')

    for source in SERVICE.glob('**/src/*/java/**/*.java'):
        content = source.read_text()
        package = re.search(r'^package ([\w.]+);', content, re.M)
        if package and package.group(1).startswith(GROUP):
            expected = Path(*package.group(1).split('.')) / source.name
            if not str(source).endswith(str(expected)):
                errors.append(f'{source}: package and directory differ')
        if re.search(r'(?:PortalSession|PortalRuntime)', source.stem):
            errors.append(f'{source}: retired component class name')

    wire = SERVICE / 'control-plane/internal/runtimewire/runtime.proto'
    if wire.read_bytes() != (SERVICE / 'control-plane/sdk/dsh/proto/runtime.proto').read_bytes():
        errors.append('Go and DSH protocol sources differ')
    protocol = wire.read_text()
    for frozen in ['package agentscope.protocol.v1;',
                   'option java_package = "io.agentscope.controlplane.proto";',
                   'option java_outer_classname = "AsdpProto";']:
        if frozen not in protocol:
            errors.append('External Java binary wire identity changed: ' + frozen)
    if MODULE + '/internal/runtimewire' not in protocol:
        errors.append('Protocol Go package differs')
    if 'module ' + MODULE not in (SERVICE / 'control-plane/go.mod').read_text():
        errors.append('Go module differs')
    if 'runtime: agentscope-java' not in (SERVICE / 'control-plane/cmd/mactl/init.go').read_text():
        errors.append('CLI scaffold differs from the Java compatibility adapter')
    # Native Harness metadata and storage contracts are now owned by AgentScope Durable.
    for component in ['agent-service', 'tool-worker']:
        application = SERVICE / component / 'src/main/resources/application.yml'
        if 'MANAGED_DURABLE_' not in application.read_text():
            errors.append(f'{application}: missing Durable deployment bindings')
    for cache in (ROOT / '.venv/lib').glob('python*/site-packages/*agentscope_service_sdk*'):
        errors.append(f'{cache}: stale editable SDK metadata remains')
    for name in OLD_CACHES:
        if (ROOT / name).exists():
            errors.append(f'{name}: stale cache remains')

    for path in active_files():
        if not path.is_file() or (path.suffix not in TEXT_SUFFIXES and path.name != 'Makefile' and not path.name.startswith('Dockerfile')):
            continue
        content = path.read_text()
        name = str(path.relative_to(ROOT))
        errors.extend(retired_issues(name, content))
        if path.suffix == '.py':
            try:
                ast.parse(content, filename=name)
                errors.extend(argparse_issues(name, content))
            except SyntaxError as error:
                errors.append(str(error))
        if path.suffix == '.md':
            for target in re.findall(r'\]\(([^)]+)\)', content):
                if '://' in target or not re.search(r'\.(?:java|go|py)(?:[#:]|$)', target):
                    continue
                reference = Path(target.split('#')[0])
                reference = reference if reference.is_absolute() else path.parent / reference
                if not reference.is_file():
                    errors.append(f'{name}: missing source link {target}')
    spec = importlib.util.spec_from_file_location('route_inventory', SERVICE / 'build-support/update-route-inventory.py')
    inventory = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(inventory)
    destination = inventory.DESTINATION
    if destination.read_text() != inventory.render():
        errors.append('Java route inventory is stale; run python3 managed-agents/build-support/update-route-inventory.py')
    for row in csv.DictReader(destination.open()):
        source = SERVICE / row['source']
        if not source.is_file():
            errors.append('Route inventory references a missing source: ' + row['source'])
        elif not re.search(r'@\w*Mapping\b', source.read_text().splitlines()[int(row['line']) - 1]):
            errors.append('Route inventory points to a non-mapping line: ' + row['source'])
    return errors


if __name__ == '__main__':
    failures = check()
    if failures:
        raise SystemExit('\n'.join(failures))
    print('Package names, entry points, runtime roles, route inventory, cache checks and protocol bindings passed.')
