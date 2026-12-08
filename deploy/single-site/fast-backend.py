#!/usr/bin/env python3
"""Replace Java artifacts in an explicitly named, existing loopback test stack."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
SERVICES = ("backend", "lab-backend")
JARS = ("voglander.jar", "onvif-server.jar")
PROJECT = re.compile(r"vg-fast-[a-z0-9][a-z0-9_-]{0,38}\Z")


def services(config):
    if "lab-backend" in config["services"]:
        return SERVICES
    return SERVICES[:1]


def validate_config(config, project):
    if not PROJECT.fullmatch(project) or config.get("name") != project:
        raise ValueError("need an isolated vg-fast-* project")
    ports = config["services"]["frontend"].get("ports", [])
    if len(ports) != 1:
        raise ValueError("frontend must have exactly one test publication")
    edge = ports[0]
    port = str(edge.get("published", ""))
    if (edge.get("host_ip") != "127.0.0.1" or edge.get("target") != 8080
        or edge.get("protocol", "tcp") != "tcp" or not port.isascii()
        or not port.isdecimal() or not 18100 <= int(port) <= 65535):
        raise ValueError("frontend must be loopback only, host port 18100–65535")
    for name, service in config["services"].items():
        if service.get("network_mode") == "host":
            raise ValueError(f"test service {name} cannot use host networking")
        for binding in service.get("ports", []):
            publication = str(binding.get("published", ""))
            if binding.get("host_ip") != "127.0.0.1" or publication == "18080":
                raise ValueError(f"test service {name} has an unsafe publication")
    for key, vol in config["volumes"].items():
        if vol.get("external") or vol.get("name") != f"{project}_{key}" or vol.get("driver_opts"):
            raise ValueError("only project-owned Compose volumes are allowed")
    for name in services(config):
        service = config["services"][name]
        data = [v for v in service.get("volumes", []) if v["target"] == "/data"]
        if len(data) != 1 or data[0]["type"] != "volume" or data[0]["source"] not in config["volumes"]:
            raise ValueError(f"{name} /data must use a project-owned Compose volume")
    return port


def overlay(directory, names=SERVICES):
    return {"services": {name: {"volumes": [
        {"type": "bind", "source": str(directory / file), "target": f"/opt/voglander/{file}",
         "read_only": True, "bind": {"create_host_path": False}} for file in JARS
    ]} for name in names}}


def up_args(timeout, names=SERVICES):
    return ["up", "-d", "--no-deps", "--no-build", "--pull", "never",
            "--force-recreate", "--wait", "--wait-timeout", str(timeout), *names]


def output(args):
    return subprocess.check_output(args, text=True).strip()


def verify_local_docker():
    endpoint = os.environ.get("DOCKER_HOST")
    if os.environ.get("DOCKER_CONTEXT") or not endpoint:
        endpoint = output(["docker", "context", "inspect", "--format",
                           "{{.Endpoints.docker.Host}}"])
    if not endpoint.startswith("unix:///"):
        raise ValueError("fast acceptance requires a local Docker Unix socket")


def verify_running(compose, project, port, names):
    bindings = json.loads(output(["docker", "inspect", "--format",
                                  "{{json .NetworkSettings.Ports}}", one_id(compose, "frontend")]))
    if bindings.get("8080/tcp") != [{"HostIp": "127.0.0.1", "HostPort": port}]:
        raise ValueError("running frontend publication does not match the isolated config")
    for service in ("frontend", *names):
        cid = one_id(compose, service)
        label = output(["docker", "inspect", "--format",
                        '{{index .Config.Labels "com.docker.compose.project"}}', cid])
        workdir = output(["docker", "inspect", "--format",
                          '{{index .Config.Labels "com.docker.compose.project.working_dir"}}', cid])
        if label != project or Path(workdir).resolve() != HERE:
            raise ValueError(f"running {service} belongs to another project or checkout")


def one_id(compose, service):
    ids = output([*compose, "ps", "-q", service]).splitlines()
    if len(ids) != 1 or not re.fullmatch(r"[0-9a-f]{12,64}", ids[0]):
        raise ValueError(f"run the isolated stock stack first (missing or ambiguous {service})")
    return ids[0]


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for data in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(data)
    return digest.hexdigest()


def stage(source, state):
    hashes = {}
    with tempfile.TemporaryDirectory(prefix="incoming-", dir=state) as tmp:
        tmp = Path(tmp)
        for name in JARS:
            jar = tmp / name
            shutil.copyfile(source / name, jar)
            if not zipfile.is_zipfile(jar):
                raise ValueError(f"{name} is not a JAR")
            hashes[name] = sha256(jar)
            jar.chmod(0o444)
        revision = hashlib.sha256(json.dumps(hashes, sort_keys=True).encode()).hexdigest()
        dest = state / revision
        if not dest.exists():
            dest.mkdir(mode=0o700)
            for name in JARS:
                (tmp / name).replace(dest / name)
        for name in JARS:
            if sha256(dest / name) != hashes[name]:
                raise ValueError(f"stored artifact changed: {name}")
        return revision, hashes


def read_revision(path):
    value = path.read_text().strip() if path.exists() else ""
    if value and not re.fullmatch(r"[0-9a-f]{64}", value):
        raise ValueError("invalid saved revision")
    return value


def select(compose, state, revision, names):
    if not revision:
        return compose
    directory = state / revision
    if not all((directory / file).is_file() for file in JARS):
        raise ValueError("missing saved artifacts")
    layer = directory / "compose.fast.json"
    layer.write_text(json.dumps(overlay(directory, names)))
    return [*compose, "-f", str(layer)]


def apply(compose, timeout, names):
    subprocess.run([*compose, *up_args(timeout, names)], check=True)


def change(target, recovery, timeout, names=SERVICES):
    try:
        apply(target, timeout, names)
    except subprocess.CalledProcessError:
        print("Health gate failed; restoring previous containers (not reverting database changes).",
              file=sys.stderr)
        apply(recovery, timeout, names)
        raise


def save_revision(path, revision):
    pending = path.with_suffix(".next")
    pending.write_text(revision + "\n")
    pending.replace(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--env-file", required=True, type=Path, help="isolated project's existing Compose env")
    parser.add_argument("--state-dir", required=True, type=Path, help="dedicated local state directory")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--artifacts", type=Path, help="directory containing both packaged JARs")
    mode.add_argument("--rollback", action="store_true", help="return to previous artifact pair or stock")
    parser.add_argument("--timeout", type=int, default=150)
    args = parser.parse_args()
    if not PROJECT.fullmatch(args.project) or not 20 <= args.timeout <= 600:
        parser.error("requires vg-fast-* project and timeout 20–600 seconds")
    compose = ["docker", "compose", "--project-directory", str(HERE), "--project-name", args.project,
               "--env-file", str(args.env_file.resolve(strict=True)), "-f", str(HERE / "compose.yml")]
    verify_local_docker()
    config = json.loads(output([*compose, "config", "--format", "json"]))
    port = validate_config(config, args.project)
    names = services(config)
    state = args.state_dir.resolve() / args.project
    state.mkdir(parents=True, exist_ok=True, mode=0o700)
    with (state / ".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        verify_running(compose, args.project, port, names)
        current, previous = state / "current", state / "previous"
        old = read_revision(current)
        if args.rollback:
            if not previous.exists():
                raise ValueError("no previous successful change to roll back")
            revision, hashes = read_revision(previous), {}
        else:
            revision, hashes = stage(args.artifacts.resolve(strict=True), state)
        if revision == old:
            print("No change: requested artifacts already selected")
            return
        target, recovery = select(compose, state, revision, names), select(compose, state, old, names)
        change(target, recovery, args.timeout, names)
        save_revision(previous, old)
        save_revision(current, revision)
        print(json.dumps({"project": args.project, "edgePort": int(port),
                          "revision": revision or "stock", "sha256": hashes}, sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as error:
        print(f"fast-backend: {error}", file=sys.stderr)
        sys.exit(1)
