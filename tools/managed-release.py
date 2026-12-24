#!/usr/bin/env python3
# Copyright 2024-2026 the original author or authors. Apache-2.0.
"""Build and validate an offline, single-architecture Managed Agents distribution."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess as sp
import sys
from tempfile import TemporaryDirectory


def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        for part in iter(lambda: f.read(1024 * 1024), b''):
            h.update(part)
    return h.hexdigest()


def output(*cmd, cwd=None):
    return sp.check_output(cmd, cwd=cwd, text=True).strip()


def required(test, reason):
    if not test:
        raise SystemExit(reason)


def revision(repo, paths):
    sources = output('git', 'ls-files', '-z', '-co', '--exclude-standard', '--', *paths, cwd=repo)
    h = hashlib.sha256()
    for name in sorted(set(sources.split('\0'))):
        path = repo / name
        if path.is_file() and not path.is_symlink() and path.suffix not in ('.log', '.env'):
            h.update((name + '\0' + digest(path)).encode())
    return dict(head=output('git', 'rev-parse', 'HEAD', cwd=repo),
                modified=bool(output('git', 'status', '--porcelain', '--', *paths, cwd=repo)),
                sourceSha256=h.hexdigest())


def package_cli(root, bundle):
    # Device inference loads Pi dynamically. Keep its resources and transitive
    # dependencies alongside the CLI even when the host has no pnpm store.
    cli = bundle / 'cli'
    sp.run(['pnpm', '--filter', '@agentrt/cli', 'deploy', '--legacy', '--offline',
            '--ignore-scripts', str(cli)], cwd=root, check=True)
    for file in ('.modules.yaml', '.pnpm-workspace-state-v1.json'):
        (cli / 'node_modules' / file).unlink(missing_ok=True)
    sp.run(['node', '--input-type=module', '-e',
            "await import('@agentrt/pi'); await import('@agentrt/codex'); await import('@agentrt/harness-tools')"],
           cwd=cli, check=True)


def package(root, bundle):
    required(not bundle.exists(), 'Choose a new output directory')
    managed = root / 'cloud-agents'
    deploy = managed / 'deploy'
    launch = root / 'tools/managed-native.sh'
    sp.run([sys.executable, root / 'tools/managed-sdk.py', 'built'], check=True)
    config = json.loads(output(launch, 'config', '--format', 'json'))
    mq = next(Path(v['source']) for v in config['services']['mq']['volumes']
              if v.get('target') == '/rocketmq')
    required((mq / 'lib/rocketmq-proxy-5.5.1.jar').is_file(), 'Expected RocketMQ 5.5.1')
    arch = output('docker', 'version', '--format', '{{.Server.Arch}}')
    docker_platform = 'linux/' + arch
    images = {role: output('docker', 'image', 'inspect', '--platform', docker_platform, '--format', '{{.Id}}', spec['image'])
              for role, spec in config['services'].items()}
    bundle.mkdir(parents=True, mode=0o700)
    for name in ('compose.yaml', 'runtime.yaml', 'pi-drain.sql', 'init-env.sh', 'postgres-init.sql', 'managed-mq-init.sh',
                 'local/compose.yaml', 'local/model.py', 'local/rocketmq.sh'):
        (bundle / name).parent.mkdir(exist_ok=True)
        shutil.copy(deploy / name, bundle / name)
    for script in ('managed-config.mjs', 'model-routes.mjs'):
        shutil.copy(root / 'tools' / 'runtime' / script, bundle / script)
    for name in ('lib', 'conf'):
        shutil.copytree(mq / name, bundle / 'rocketmq' / name)
    for name in ('NOTICE', 'LICENSE'):
        if (mq / name).is_file():
            shutil.copy(mq / name, bundle / 'rocketmq' / name)
    package_cli(root, bundle)
    for folder, target in [('sdk/agent/typescript', 'node_modules/@agentrt/agent-sdk'),
                           ('sdk/agent/runtime-ts', 'node_modules/@agentrt/runtime-sdk'),
                           ('runtime/protocol', 'node_modules/@agentrt/protocol'),
                           ('clients/acp', 'acp')]:
        shutil.copytree(root / folder / 'dist', bundle / target / 'dist',
                        ignore=shutil.ignore_patterns('*.map', '*.tsbuildinfo'))
        shutil.copy(root / folder / 'package.json', bundle / target)
    client = root / 'sdk/agent/java'
    (bundle / 'java').mkdir()
    with TemporaryDirectory(dir=bundle) as tmp:
        path = Path(tmp) / 'classpath'
        sp.run(['mvn', '-B', '-ntp', '-T1', '-pl', 'sdk/agent/java', '-am', 'package', '-DskipTests',
                'dependency:build-classpath', '-DincludeScope=runtime',
                '-Dmdep.outputFile=' + str(path)], cwd=root, check=True)
        for file in path.read_text().strip().split(os.pathsep):
            shutil.copy(file, bundle / 'java')
    jar, = (client / 'target').glob('agent-sdk-*-SNAPSHOT.jar')
    shutil.copy(jar, bundle / 'java')
    shutil.copy(__file__, bundle / 'run.py')
    (bundle / 'run.py').chmod(0o755)
    shutil.copy(root / 'conformance/managed-contract.json', bundle / 'managed-contract.json')
    tags = {}
    for role, image in images.items():
        tag = 'agentrt-offline/' + role + ':' + image.split(':')[1]
        sp.run(['docker', 'tag', config['services'][role]['image'], tag], check=True)
        tags[role] = tag
    sp.run(['docker', 'save', '--platform', docker_platform, '-o', bundle / 'images.tar', *tags.values()], check=True)
    pi = json.loads((root / 'harnesses/pi/package.json').read_text())['dependencies']['@earendil-works/pi-coding-agent']
    manifest = dict(arch=arch, tags=tags,
                    managedEngine=dict(harness='pi', harnessVersion=pi),
                    clients=revision(root, ['tools', 'clients', 'harnesses', 'sdk/agent', 'sdk/adapter', 'runtime/protocol',
                                            'pnpm-lock.yaml', 'conformance']),
                    platform=revision(root, ['cloud-agents', 'pom.xml']),
                    sdk=json.loads((root / '.artifacts/managed-sdk.json').read_text()),
                    images=images,
                    files={str(f.relative_to(bundle)): digest(f) for f in sorted(bundle.rglob('*'))
                           if f.is_file()})
    (bundle / 'manifest.json').write_text(json.dumps(manifest, indent=2, sort_keys=True) + '\n')
    print('Offline package ready:', bundle)


def launch(base, command, args):
    if command in ('cli', 'acp'):
        os.environ.setdefault('AGENTRT_URL', 'http://127.0.0.1:' + os.environ.get('AGENTRT_OFFLINE_PORT', '18081'))
        os.environ.setdefault('AGENTRT_HOME', str(Path.home() / '.agentrt-offline'))
        os.execvp('node', ['node', str(base / command / 'dist/index.js'), *args])
    os.chdir(base)
    manifest = json.loads(Path('manifest.json').read_text())
    required(command in ('up', 'verify', 'ps', 'port', 'down'), 'Expected up, verify, ps, down, cli or acp')
    if command in ('up', 'verify'):
        for name, sha in manifest['files'].items():
            required(Path(name).is_file() and digest(Path(name)) == sha, 'Checksum mismatch: ' + name)
        print('Verified', len(manifest['files']), 'packaged files', flush=True)
        if command == 'verify':
            return
        required(output('docker', 'version', '--format', '{{.Server.Arch}}') == manifest['arch'],
                 'Container architecture mismatch')
        sp.run(['docker', 'load', '-i', 'images.tar'], check=True)
        os.environ['ROCKETMQ_DIST'] = str(base / 'rocketmq')
        sp.run(['bash', 'init-env.sh', '--local', '2.1.0-dev', 'agentrt-native'], check=True)
        sp.run(['node', '--env-file=local/.env', 'managed-config.mjs', 'local/.env.runtime'], check=True)
        pins = {}
        for role, image in manifest['images'].items():
            tag = manifest['tags'][role]
            actual = output('docker', 'image', 'inspect', '--platform', 'linux/' + manifest['arch'],
                            '--format', '{{.Id}}', tag)
            required(actual == image, 'Loaded image mismatch: ' + role)
            pins[role] = dict(image=tag, pull_policy='never')
        Path('pins.json').write_text(json.dumps(dict(services=pins)))
        args = ['-d', '--wait', '--wait-timeout', '300', *args]
    project = os.environ.get('AGENTRT_OFFLINE_PROJECT', 'agentrt-offline')
    required(project.startswith('agentrt-offline'), 'Use an isolated agentrt-offline project')
    port = int(os.environ.get('AGENTRT_OFFLINE_PORT', '18081'))
    os.environ.update(GATEWAY_PORT=str(port), CONTROL_PLANE_PUBLIC_PORT=str(port),
                      BIND_ADDRESS='127.0.0.1',
                      MANAGED_AGENTS_OAUTH_PUBLIC_URL='http://localhost:' + str(port))
    os.execvp('docker', ['docker', 'compose', '-p', project, '--env-file', 'local/.env',
                         '--env-file', 'local/.env.runtime', '-f', 'compose.yaml', '-f', 'local/compose.yaml',
                         '-f', 'runtime.yaml', '-f', 'pins.json', command, *args])


if __name__ == '__main__':
    here = Path(__file__).resolve().parent
    if sys.argv[1:2] == ['bundle'] and len(sys.argv) == 3 and (here / 'managed-sdk.py').is_file():
        package(here.parent, Path(sys.argv[2]).resolve())
    elif len(sys.argv) >= 2 and (here / 'manifest.json').exists():
        launch(here, sys.argv[1], sys.argv[2:])
    else:
        raise SystemExit('Usage: managed-native.sh bundle NEW_DIRECTORY or run.py up|verify|ps|down|cli|acp')
