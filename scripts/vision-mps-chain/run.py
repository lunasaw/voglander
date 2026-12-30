#!/usr/bin/env python3
"""Run from a clean Voglander worktree with a Python 3.11 Ultralytics environment.

python -B scripts/vision-mps-chain/run.py --model /path/to/yolo26n-pose.pt \
  --device-script /path/to/device-simulator/scripts/vision-zlm-smoke.sh

Requires Apple Silicon MPS, local Maven dependencies, redis-server, FFmpeg
and the simulator's serve/switch/stop commands with single-threaded H.264
publishing. PERSON_JPEG and ABSENT_JPEG select local photos. The packaged
simulator defaults to the accepted bus and coffee photos. Private evidence is
retained in the printed directory, including camera images. No public stack
is used.
"""
import argparse
import contextlib
import hashlib
import os
import shutil
import socket
import subprocess
import sys
import sysconfig
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TEST_PACKAGE = "io.github.lunasaw.voglander.service.task"
MODEL_SHA = "eb3bb8268828aeaf515cec23a4bfafd793944a86fe9af94ba7823609c14522a9"


def prepare_worker(run):
    # The production supervisor refuses symlink executables. Do not modify the
    # operator's venv or copy its model cache into the checkout.
    env = run / "venv"
    subprocess.run([sys.executable, "-I", "-B", "-m", "venv", "--copies",
                    "--without-pip", env], check=True)
    site = env / "lib/python3.11/site-packages"
    site.joinpath("packages.pth").write_text(sysconfig.get_path("purelib") + "\n")
    shutil.copyfile(Path(__file__).with_name("observe.py"), site / "sitecustomize.py")
    subprocess.run([env / "bin/python", "-I", "-B", "-c", """
import torch, ultralytics
if not torch.backends.mps.is_available() or torch.ones(1, device="mps").device.type != "mps":
    raise SystemExit("Apple MPS is required")
print("torch", torch.__version__, "ultralytics", ultralytics.__version__, "MPS available")
"""], check=True, cwd=run)


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


@contextlib.contextmanager
def dependencies(run, device):
    # The application test profile defaults to SIP 5060/5061. Disable the
    # stack in Spring and reserve distinct ephemeral configuration ports.
    with contextlib.ExitStack() as probes:
        for name in ("CHAIN_REDIS_PORT", "CHAIN_SIP_PORT", "CHAIN_CLIENT_PORT"):
            probe = probes.enter_context(socket.socket())
            probe.bind(("127.0.0.1", 0))
            os.environ[name] = str(probe.getsockname()[1])
    port = os.environ["CHAIN_REDIS_PORT"]
    with contextlib.ExitStack() as stack:
        log = stack.enter_context((run / "services.log").open("w"))
        redis = subprocess.Popen(["redis-server", "--bind", "127.0.0.1", "--port", port,
                                  "--dir", run, "--save", "", "--appendonly", "no"],
                                 cwd=run, stdout=log, stderr=log)
        stack.callback(stop, redis)
        media = run / "device"
        media.mkdir()
        server = subprocess.Popen([device, "serve", media], cwd=run, stdout=log, stderr=log)
        stack.callback(stop, server)
        try:
            for _ in range(900):
                if server.poll() is not None or redis.poll() is not None:
                    raise RuntimeError("isolated service exited, see services.log")
                if (media / "ready.json").is_file():
                    yield redis.pid
                    return
                time.sleep(0.2)
            raise TimeoutError("device did not become ready")
        finally:
            if server.poll() is None:
                subprocess.run([device, "stop", media], cwd=run, stdout=log, stderr=log,
                               check=True, timeout=30)
                server.wait(timeout=30)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device-script", type=Path, required=True)
    parser.add_argument("--model", type=Path, required=True)
    scenario = parser.add_mutually_exclusive_group()
    scenario.add_argument("--scheduled", action="store_true",
                          help="let Spring drive scans, evidence and redelivery, then revoke active grants")
    scenario.add_argument("--product", action="store_true",
                          help="sign in as three users and exercise the HTTP pipeline and evidence APIs")
    scenario.add_argument("--versions", action="store_true",
                          help="test an upgrade during capture using explicit ABSENT_JPEG and PERSON_JPEG samples")
    args = parser.parse_args()
    if args.versions:
        if not all(os.getenv(key) for key in ("ABSENT_JPEG", "PERSON_JPEG")):
            parser.error("--versions requires both ABSENT_JPEG and PERSON_JPEG for the server-side trial")
        test_class, method = f"{TEST_PACKAGE}.VisionPipelineMpsChainTest", "upgradeWhileCapturing"
    elif args.product:
        test_class, method = f"{TEST_PACKAGE}.VisionPipelineMpsChainTest", "publishOperateAndReview"
    elif args.scheduled:
        test_class, method = f"{TEST_PACKAGE}.VisionScheduledMpsChainTest", "observeScheduledDispatch"
    else:
        test_class, method = f"{TEST_PACKAGE}.VisionMpsChainTest", "continuousPresenceOnMps"
    # Path.absolute() keeps ".." components. Normalize relative CLI paths without
    # resolving symlinks, which must remain visible to the trusted catalog.
    model = Path(os.path.abspath(args.model.expanduser()))
    device = args.device_script.resolve(strict=True)
    if sys.version_info[:2] != (3, 11):
        parser.error("run with Python 3.11 from the installed Ultralytics environment")
    if (model.is_symlink() or model.name != "yolo26n-pose.pt"
            or hashlib.sha256(model.read_bytes()).hexdigest() != MODEL_SHA):
        parser.error("expected pinned Ultralytics yolo26n-pose.pt")
    os.umask(0o077)
    run = Path(tempfile.mkdtemp(prefix="vision-chain-", dir="/tmp"))
    print("Private evidence", run, flush=True)
    os.environ.update(VOG_TEST_MPS_CHAIN="true", CHAIN_DIR=str(run), CHAIN_DEVICE=str(device), CHAIN_MODEL=str(model),
                      CHAIN_WORKER=str(ROOT / "plugins/vision-runtime/realtime_worker.py"),
                      PYTORCH_ENABLE_MPS_FALLBACK="0", YOLO_OFFLINE="true",
                      YOLO_CONFIG_DIR=str(run / "yolo"), MPLCONFIGDIR=str(run / "mpl"))
    # The simulator runs under the private evidence directory, not the caller's cwd.
    for name in ("PERSON_JPEG", "ABSENT_JPEG"):
        if os.getenv(name):
            os.environ[name] = str(Path(os.environ[name]).expanduser().resolve(strict=True))
    prepare_worker(run)
    with dependencies(run, device) as redis_pid:
        os.environ["CHAIN_REDIS_PID"] = str(redis_pid)
        started = time.time_ns()
        command = ["mvn", "-o", "-B", "-pl", "voglander-web", "-am", "-Dmaven.compiler.release=17",
                   f"-Duser.home={run}", f"-Dtest={test_class}#{method}", "-Dsurefire.failIfNoSpecifiedTests=false", "test"]
        # Isolate application logs and settings while keeping offline Maven's configured cache.
        settings = Path.home() / ".m2/settings.xml"
        if settings.is_file():
            command.extend(["-s", str(settings)])
        else:
            command.append(f"-Dmaven.repo.local={Path.home() / '.m2/repository'}")
        with (run / "maven.log").open("w") as log:
            subprocess.run(command, cwd=ROOT, stdout=log, stderr=log, check=True, timeout=420)
        reports = [p for p in (ROOT / "voglander-web/target").rglob(f"TEST-{test_class}.xml")
                   if p.stat().st_mtime_ns >= started]
        if len(reports) != 1:
            raise RuntimeError("expected one fresh Surefire report")
        suite = ET.parse(reports[0]).getroot()
        if ([(case.get("classname"), case.get("name")) for case in suite.findall("testcase")] != [(test_class, method)]
                or any(suite.get(k) != "0" for k in ("skipped", "errors", "failures"))):
            raise RuntimeError("targeted test missing, skipped or failed")
        shutil.copyfile(reports[0], run / "surefire.xml")
    print("PASS", test_class, method)


if __name__ == "__main__":
    main()
