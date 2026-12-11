#!/usr/bin/env python3
"""Disposable two-instance localhost acceptance. Never opens an operational browser profile."""
import argparse
from dataclasses import dataclass, field
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import time
from urllib.request import Request, build_opener, HTTPRedirectHandler, ProxyHandler

PORT = re.compile(r"127\.0\.0\.1:([0-9]{1,5})\Z")
ID = re.compile(r"[0-9a-f]{12,64}\Z")
IMAGE = re.compile(r"sha256:[0-9a-f]{64}\Z")
OWN_LABEL = "io.github.lunasaw.onebox.acceptance"
HERE = Path(__file__).resolve().parent


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


HTTP = build_opener(ProxyHandler({}), NoRedirect())


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=55).strip()


def local_endpoint():
    endpoint = os.environ.get("DOCKER_HOST")
    if os.environ.get("DOCKER_CONTEXT") or not endpoint:
        endpoint = docker("context", "inspect", "--format", "{{.Endpoints.docker.Host}}", docker("context", "show"))
    if not endpoint.startswith("unix:///"):
        raise RuntimeError("acceptance requires a local Docker Unix socket")


def localhost(mapping):
    m = PORT.fullmatch(mapping)
    if not m or not 1024 <= int(m[1]) <= 65535 or int(m[1]) in {18080, 18949, 28180, 28181}:
        raise ValueError("Docker must publish a distinct disposable IPv4 loopback port")
    return "http://" + mapping


def owned(typ, name, author, d=docker):
    data = json.loads(d(typ, "inspect", name))[0]
    labels = (data.get("Config") or data).get("Labels") or {}
    return labels.get(OWN_LABEL) == author


@dataclass
class Disposable:
    token: str
    run: object = docker
    pending: list = field(default_factory=list)

    def track(self, typ, handle):
        self.pending.append((typ, handle))
        return handle

    def remove(self, typ, handle):
        if (typ, handle) not in self.pending or not owned(typ, handle, self.token, self.run):
            raise RuntimeError("cleanup refused: resource not created by this acceptance invocation")
        self.run(typ, "rm", *(("-f",) if typ == "container" else ()), handle)
        self.pending.remove((typ, handle))

    def close(self):
        failures = []
        for typ, ref in reversed(self.pending.copy()):
            try:
                self.remove(typ, ref)
            except (OSError, subprocess.SubprocessError, RuntimeError, ValueError) as problem:
                failures.append((typ, ref, type(problem).__name__))
        if failures:
            raise RuntimeError(f"onebox-owned cleanup incomplete: {failures}")


def provision(scope, letter, image):
    name = f"voglander-onebox-qa-{scope.token}-{letter}"
    args = ("--label", f"{OWN_LABEL}={scope.token}")
    net = scope.track("network", scope.run("network", "create", *args, name))
    if not ID.fullmatch(net):
        raise RuntimeError("unexpected network identity")
    # A fresh named volume copies up the non-root seed directories independently.
    vol = scope.run("volume", "create", *args, name)
    if vol != name:
        raise RuntimeError("unexpected volume name")
    scope.track("volume", vol)
    # Leave the daemon PID limit in force. A 256-process cap was too low for
    # the two JVMs plus the media worker even at idle; retain other hardening.
    ctr = scope.track("container", scope.run("run", "-d", "--pull=never", "--name", name, *args,
        "--network", name, "--publish", "127.0.0.1::8080",
        "--mount", f"type=volume,src={vol},dst=/data",
        "--security-opt", "no-new-privileges", "--cap-drop", "ALL", "--memory", "2g", image))
    if not ID.fullmatch(ctr):
        raise RuntimeError("unexpected container identity")
    return ctr, localhost(scope.run("port", ctr, "8080/tcp"))


def fetch(origin, path):
    with HTTP.open(Request(origin + path), timeout=3) as r:
        if r.status != 200:
            raise OSError("not HTTP 200")
        return r.read(512 * 1024)


def ready(origin, scope, ctr):
    deadline = time.monotonic() + 145
    while time.monotonic() < deadline:
        try:
            root = fetch(origin, "/")
            if b"<html" not in root.lower():
                raise ValueError("root is not HTML")
            reply = json.loads(fetch(origin, "/api/api/v1/health"))
            if reply.get("code") != 0 or reply.get("data", {}).get("status") != "UP":
                raise ValueError("backend is not ready")
            return
        except (OSError, ValueError, AttributeError):
            if scope.run("inspect", "--format", "{{.State.Running}}", ctr) != "true":
                raise RuntimeError("onebox exited before HTTP readiness")
            time.sleep(1)
    raise RuntimeError("frontend root / backend health not ready")


def mark(scope, ctr, letter):
    # Fixed data-fixture shape; no device/task/database insertion.
    scope.run("exec", ctr, "sh", "-ceu",
              'umask 077; test ! -e /data/onebox-qa-marker; printf %s "$1" > /data/onebox-qa-marker', "marker", letter)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("image", help="exact local image ID (sha256:...)")
    ap.add_argument("--playwright-module", type=Path, required=True, help="audited installed Playwright index.mjs")
    ap.add_argument("--chrome", type=Path, required=True, help="native sandbox-capable Chrome executable")
    a = ap.parse_args()
    if not IMAGE.fullmatch(a.image):
        ap.error("provide an exact preloaded local Docker image ID")
    if not a.playwright_module.is_absolute() or not a.playwright_module.is_file() or not a.chrome.is_absolute() or not a.chrome.is_file():
        ap.error("provide explicit installed Playwright and native Chrome paths")
    local_endpoint()
    if docker("image", "inspect", "--format", "{{.Os}}/{{.Architecture}} {{.Config.User}}", a.image) != "linux/arm64 10001:10001":
        ap.error("candidate isn't the non-root Linux ARM64 onebox")

    def stop(_signum, _frame):
        raise KeyboardInterrupt("acceptance cancelled")
    signal.signal(signal.SIGTERM, stop)
    scope = Disposable(secrets.token_hex(8))
    try:
        a_id, a_origin = provision(scope, "a", a.image)
        b_id, b_origin = provision(scope, "b", a.image)
        if a_origin == b_origin:
            raise RuntimeError("acceptance instances share a host port")
        ready(a_origin, scope, a_id)
        ready(b_origin, scope, b_id)
        mark(scope, a_id, "A")
        mark(scope, b_id, "B")
        for ctr, marker in ((a_id, "A"), (b_id, "B")):
            if scope.run("exec", ctr, "cat", "/data/onebox-qa-marker") != marker:
                raise RuntimeError("isolated data markers differ")
        subprocess.run(["node", str(HERE / "browser.mjs"), str(a.playwright_module), str(a.chrome),
                        a_origin, b_origin], check=True, timeout=90)
        scope.remove("container", a_id)
        ready(b_origin, scope, b_id)
        if scope.run("exec", b_id, "cat", "/data/onebox-qa-marker") != "B":
            raise RuntimeError("remaining candidate lost its own state")
        print("peer_removal=PASS surviving_root_and_health=PASS isolated_state=PASS")
    except (Exception, KeyboardInterrupt):
        for typ, ctr in scope.pending.copy():
            if typ != "container":
                continue
            try:
                print(scope.run("inspect","--format","state={{.State.Status}} exit={{.State.ExitCode}} oom={{.State.OOMKilled}}",ctr),
                      file=sys.stderr)
                allowed = {"ready redis","ready zlm","ready backend","ready simulator","ready frontend",
                           "onebox supervised service exited"}
                for line in scope.run("logs","--tail","80",ctr).splitlines():
                    if line in allowed:
                        print(line,file=sys.stderr)
            except (OSError, subprocess.SubprocessError):
                pass
        raise
    finally:
        scope.close()
        print("temporary_containers_volumes_networks_remaining=0")


if __name__ == "__main__":
    main()
