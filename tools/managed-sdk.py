# Copyright 2024-2026 the original author or authors. Apache-2.0.
"""Identify the AgentScope SNAPSHOT inside the Managed Agents Spring Boot jars."""

import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tarfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / ".artifacts" / "managed-sdk.json"
ROLES = ("agent-service", "tool-worker")


def record(revision, dirty, *modules):
    # Read only artifacts from the selected reactor. A developer may have other
    # SNAPSHOT builds in the local repository with exactly the same coordinates.
    expected = {name + "-2.1.0-SNAPSHOT.jar" for name in modules}
    hashes = {}
    for jar in Path.cwd().glob("agentscope-*/**/target/agentscope-*-SNAPSHOT.jar"):
        if jar.name in expected:
            hashes[jar.name] = hashlib.sha256(jar.read_bytes()).hexdigest()
    if hashes.keys() != expected:
        raise SystemExit(f"Missing SDK jars: {sorted(expected - hashes.keys())}")
    MANIFEST.parent.mkdir(exist_ok=True)
    data = dict(revision=revision, dirty=bool(dirty), hashes=hashes)
    tmp = MANIFEST.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n")
    tmp.replace(MANIFEST)


def live_jar(role):
    container = subprocess.check_output(
        [ROOT / "tools/managed-native.sh", "ps", "-q", role], text=True
    ).strip()
    if not container:
        raise SystemExit(f"Start {role} first")
    with subprocess.Popen(["docker", "cp", container + ":/app.jar", "-"],
                          stdout=subprocess.PIPE) as proc:
        with tarfile.open(fileobj=proc.stdout, mode="r|*") as archive:
            files = [archive.extractfile(f).read() for f in archive if f.isfile()]
        if proc.wait() or len(files) != 1:
            raise SystemExit(f"Cannot read {role} /app.jar")
        return io.BytesIO(files[0])


def check(live):
    if not MANIFEST.is_file():
        raise SystemExit("Run tools/managed-native.sh sdk <checkout> first")
    data = json.loads(MANIFEST.read_text())
    print("AgentScope Java", data["revision"], "(local changes)" if data["dirty"] else "")
    seen = set()
    for role in ROLES:
        if live:
            jar = live_jar(role)
        else:
            folder = ROOT / "managed-agents" / role
            jar, = (folder / "target").glob("managed-agents-*-exec.jar")
        with ZipFile(jar) as app:
            libs = [p for p in app.namelist()
                    if p.startswith("BOOT-INF/lib/agentscope-") and p.endswith(".jar")]
            if not libs:
                raise SystemExit(f"No AgentScope jars in {role}")
            for lib in libs:
                name = Path(lib).name
                if hashlib.sha256(app.read(lib)).hexdigest() != data["hashes"].get(name):
                    raise SystemExit(f"SDK mismatch in {role}: {name}. Rebuild SDK and platform.")
                seen.add(name)
            print(role, len(libs), "verified")
    # Model adapters are used by the SDK test fixtures only. Production inference runs in Agent Worker.
    missing = {name for name in data["hashes"].keys() - seen
               if not name.startswith("agentscope-extensions-model-")}
    if missing:
        raise SystemExit(f"SDK jars missing from platform: {sorted(missing)}")
    print(len(seen), "distinct AgentScope jars verified")


if __name__ == "__main__":
    if sys.argv[1] == "record":
        record(*sys.argv[2:])
    elif sys.argv[1] in ("running", "built"):
        check(sys.argv[1] == "running")
    else:
        raise SystemExit("Expected record, running or built")
