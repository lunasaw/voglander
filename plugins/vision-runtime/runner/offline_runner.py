#!/usr/bin/env python3
"""Platform-owned Linux CPU runner. No ZIP extraction, host execution or network fallback."""
import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import platform
import pwd
import re
import selectors
import signal
import stat
import subprocess
import sys
import tempfile
import time
from urllib.parse import quote
import uuid

PODMAN = "/usr/bin/podman"
BUNDLE = "/run/vision/bundle"
WORK = "/opt/vision"
CONDA = "/opt/conda/bin/conda"
PYTHON = WORK + "/env/bin/python"
MIB = 1024 * 1024
MAX_FILE = 512 * MIB
MAX_TOTAL = 1024 * MIB
MAX_FILES = 4096
MAX_TMPFS = 4 * 1024 * MIB
OUTPUT = MIB
JSON_LIMIT = 4 * MIB
LOCK_LIMIT = MIB
ENGINE_CONFIG = b'[containers]\nvolumes=[]\ndevices=[]\nenv=[]\n[engine]\nevents_logger="none"\n'
SAFE_PATH = re.compile(r"[A-Za-z0-9_][A-Za-z0-9._+/-]{0,239}")
HEX = re.compile(r"[0-9a-f]{64}")
ID = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}")
IMAGE = re.compile(r"[a-z0-9][a-z0-9./:_-]{0,200}@sha256:[a-f0-9]{64}")
MODULE = re.compile(r"app(?:\.[a-zA-Z_][a-zA-Z_0-9]*){1,5}")
PIP_LINE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]*==[A-Za-z0-9][A-Za-z0-9.+!_-]*(?: +--hash=sha256:[a-f0-9]{64})+")
# Only this platform-owned wrapper enters reviewed bundle code. No activation, env scripts, shell, or ambient cwd.
SELFTEST = ("import runpy,sys; sys.path.insert(0,'/run/vision/bundle'); "
            "module=sys.argv.pop(1); runpy.run_module(module,run_name='__main__',alter_sys=True)")


class Rejected(Exception):
    """Stable codes only; arbitrary plugin output and paths do not leave the worker."""


def require(ok, code):
    if not ok:
        raise Rejected(code)


def checked_json(data, limit=JSON_LIMIT):
    require(isinstance(data, bytes) and 0 < len(data) <= limit, "JSON_LIMIT")
    def pairs(entries):
        result = {}
        for k, v in entries:
            require(k not in result, "JSON_DUPLICATE_KEY")
            result[k] = v
        return result
    def bad_constant(_):
        raise Rejected("JSON_INVALID")
    try:
        return json.loads(data.decode("utf-8"), object_pairs_hook=pairs, parse_constant=bad_constant)
    except (ValueError, UnicodeError, RecursionError) as ex:
        raise Rejected("JSON_INVALID") from ex


def sha_json(data):
    try:
        raw = json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    except (TypeError, ValueError, RecursionError) as ex:
        raise Rejected("JSON_INVALID") from ex
    return hashlib.sha256(raw).hexdigest()


def relative(value):
    return (isinstance(value, str) and bool(SAFE_PATH.fullmatch(value))
            and all(part not in ("", ".", "..") and not part.startswith("-") for part in value.split("/")))


def sha(value):
    return isinstance(value, str) and bool(HEX.fullmatch(value))


def local_directory(path):
    path = Path(path)
    try:
        require(path.is_absolute() and path.resolve(strict=True) == path and path.is_dir()
                and not re.search(r"[:\s,]", str(path)), "ROOT_NOT_LOCAL")
    except OSError as ex:
        raise Rejected("ROOT_NOT_LOCAL") from ex
    return path


@contextmanager
def confined_file(root, name):
    require(relative(name), "ARTIFACT_PATH")
    directory = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    leaf = None
    try:
        parts = name.split("/")
        for segment in parts[:-1]:
            child = os.open(segment, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=directory)
            os.close(directory)
            directory = child
        leaf = os.open(parts[-1], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
        info = os.fstat(leaf)
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, "ARTIFACT_INVALID")
        with os.fdopen(leaf, "rb") as stream:
            leaf = None
            yield stream, info.st_size
    except OSError as ex:
        raise Rejected("ARTIFACT_INVALID") from ex
    finally:
        os.close(directory)
        if leaf is not None:
            os.close(leaf)


def clone_artifacts(files, source, destination):
    total = 0
    unfolded = set()
    for name, expected in files.items():
        require(relative(name) and name.casefold() not in unfolded and sha(expected), "ARTIFACT_INDEX_INVALID")
        unfolded.add(name.casefold())
        with confined_file(source, name) as (stream, size):
            require(0 <= size <= MAX_FILE and total + size <= MAX_TOTAL, "ARTIFACT_LIMIT")
            target = destination / name
            try:
                target.parent.mkdir(parents=True, exist_ok=True)
                digest = hashlib.sha256()
                count = 0
                with target.open("xb") as out:
                    for chunk in iter(lambda: stream.read(MIB), b""):
                        count += len(chunk)
                        require(count <= size, "ARTIFACT_MISMATCH")
                        digest.update(chunk)
                        out.write(chunk)
            except OSError as ex:
                raise Rejected("STAGING_FAILED") from ex
            require(count == size and digest.hexdigest() == expected, "ARTIFACT_MISMATCH")
            total += count
    return total


def read_small(root, name, limit):
    with confined_file(root, name) as (stream, size):
        require(size <= limit, "ARTIFACT_LIMIT")
        data = stream.read(limit + 1)
        require(len(data) == size, "ARTIFACT_MISMATCH")
        return data


def authorize(policy, plan):
    require(isinstance(policy, dict) and isinstance(plan, dict), "PLAN_INVALID")
    require(set(plan) == {"bundleSha256", "profileId", "files", "profileArtifacts", "manifest"}, "PLAN_INVALID")
    plans = policy.get("approvedPlans")
    profiles = policy.get("baseProfiles")
    require(isinstance(plans, dict) and isinstance(profiles, dict), "POLICY_INVALID")
    stamp = sha_json(plan)
    bundle = plan.get("bundleSha256")
    require(sha(bundle) and plans.get(stamp) == bundle, "PLAN_NOT_APPROVED")
    manifest, pid, files, selected = (plan[n] for n in ("manifest", "profileId", "files", "profileArtifacts"))
    require(isinstance(manifest, dict) and isinstance(pid, str) and bool(ID.fullmatch(pid))
            and isinstance(files, dict) and 0 < len(files) <= MAX_FILES
            and isinstance(selected, dict) and 0 < len(selected) <= len(files), "PLAN_INVALID")
    require(isinstance(manifest.get("runtimes"), list), "PROFILE_INVALID")
    declared = [p for p in manifest["runtimes"] if isinstance(p, dict) and p.get("id") == pid]
    require(len(declared) == 1, "PROFILE_INVALID")
    profile = declared[0]
    require(profile.get("accelerator") == "cpu", "GPU_NOT_VERIFIED")
    require((profile.get("platform"), profile.get("condaSubdir")) == ("linux/amd64", "linux-64"), "PLATFORM_NOT_VERIFIED")
    base = profile.get("baseProfile")
    require(isinstance(base, str) and isinstance(profiles.get(base), dict), "BASE_NOT_APPROVED")
    image = profiles[base].get("image")
    allowed = profiles[base].get("dependencies")
    require(isinstance(image, str) and bool(IMAGE.fullmatch(image))
            and isinstance(allowed, list) and all(sha(x) for x in allowed), "BASE_NOT_APPROVED")
    require(all(relative(k) and sha(v) and files.get(k) == v for k, v in selected.items()), "ARTIFACT_INDEX_INVALID")
    require(all(relative(profile.get(key)) for key in ("condaPackages", "wheelhouse", "explicitLocal", "pipLock")),
            "PROFILE_INVALID")
    require(all(profile[key] in files for key in ("explicitLocal", "pipLock")), "ARTIFACT_INDEX_INVALID")
    cbase, wbase = profile["condaPackages"] + "/", profile["wheelhouse"] + "/"
    conda = {name for name in selected if name.startswith(cbase)}
    wheels = {name for name in selected if name.startswith(wbase)}
    require(bool(conda) and not cbase.startswith(wbase) and not wbase.startswith(cbase)
            and all(name.endswith((".conda", ".tar.bz2")) for name in conda)
            and all(name.endswith(".whl") for name in wheels), "DEPENDENCY_FORMAT")
    allowed = set(allowed)
    require(all(selected[name] in allowed for name in conda | wheels), "DEPENDENCY_NOT_APPROVED")
    selftest = manifest.get("selfTest")
    require(isinstance(selftest, dict), "SELFTEST_INVALID")
    module = selftest.get("entrypoint")
    require(isinstance(module, str) and bool(MODULE.fullmatch(module))
            and module.replace(".", "/") + ".py" in files
            and all(relative(selftest.get(key)) and selftest[key] in files for key in ("positive", "negative", "expected")),
            "SELFTEST_INVALID")
    return stamp, image, profile, selftest, conda, wheels


def read_locks(staged, profile, conda, wheels, selected):
    try:
        lines = read_small(staged, profile["explicitLocal"], LOCK_LIMIT).decode("utf-8").splitlines()
        items = [line.strip() for line in lines if line.strip() and not line.strip().startswith("#")]
        require(bool(items) and items[0] == "@EXPLICIT", "CONDA_LOCK_INVALID")
        items = items[1:]
        require(len(items) == len(conda) and set(items) == conda, "CONDA_LOCK_INVALID")
        pip = read_small(staged, profile["pipLock"], LOCK_LIMIT).decode("utf-8")
        requirements = [line.strip() for line in pip.splitlines() if line.strip() and not line.strip().startswith("#")]
        require(all(PIP_LINE.fullmatch(row) for row in requirements), "PIP_LOCK_INVALID")
        hashes = {h for row in requirements for h in re.findall(r"--hash=sha256:([a-f0-9]{64})", row)}
        require(hashes == {selected[name] for name in wheels}, "PIP_LOCK_INVALID")
    except UnicodeError as ex:
        raise Rejected("LOCK_INVALID") from ex
    uris = ("file://" + BUNDLE + "/" + quote(name, safe="/") for name in items)
    return "@EXPLICIT\n" + "\n".join(uris) + "\n", bool(requirements)


def expected_selftest(data):
    require(isinstance(data, dict) and set(data) == {"positive", "negative"}
            and isinstance(data["positive"], list) and data["positive"] and data["negative"] == [], "SELFTEST_INVALID")
    return sha_json(data)


def run_job(policy, plan, bundle_root, scratch, engine):
    stamp, image, profile, selftest, conda, wheels = authorize(policy, plan)
    bundle_root, scratch = local_directory(bundle_root), local_directory(scratch)
    require(not (bundle_root.is_relative_to(scratch) or scratch.is_relative_to(bundle_root)), "ROOTS_OVERLAP")
    with tempfile.TemporaryDirectory(prefix="vog-run-", dir=scratch) as run:
        run = Path(run)
        bundle, work = (run / d for d in ("bundle", "work"))
        bundle.mkdir(mode=0o700)
        work.mkdir(mode=0o700)
        (work/"pkgs").mkdir(mode=0o700)
        copied = clone_artifacts(plan["files"], bundle_root, bundle)
        explicit, install_wheels = read_locks(bundle, profile, conda, wheels, plan["profileArtifacts"])
        expected = expected_selftest(checked_json(read_small(bundle, selftest["expected"], OUTPUT), OUTPUT))
        (work/"explicit.txt").write_text(explicit, encoding="utf-8")
        (work/"condarc").write_text("channels: []\ndefault_channels: []\ncreate_default_packages: []\noffline: true\n",
                                    encoding="utf-8")
        engine.preflight(profile, image)
        engine.invoke("conda", image, bundle, work, (CONDA, "--no-plugins", "create", "--yes", "--offline",
                      "--no-default-packages", "--copy", "--prefix", WORK + "/env", "--file", WORK + "/explicit.txt"))
        prefix = work/"env"
        require(prefix.is_dir() and not prefix.is_symlink(), "PREFIX_NOT_CREATED")
        if install_wheels:
            engine.invoke("pip-install", image, bundle, work, (PYTHON, "-I", "-m", "pip", "install", "--no-index",
                          "--find-links", BUNDLE + "/" + profile["wheelhouse"], "--only-binary=:all:",
                          "--require-hashes", "--no-deps", "--no-cache-dir", "--no-compile",
                          "--disable-pip-version-check", "-r", BUNDLE + "/" + profile["pipLock"]))
        engine.invoke("pip-check", image, bundle, work, (PYTHON, "-I", "-m", "pip", "check"))
        actual = engine.invoke("selftest", image, bundle, work, (PYTHON, "-I", "-B", "-c", SELFTEST, selftest["entrypoint"],
                              "--positive", BUNDLE + "/" + selftest["positive"], "--negative", BUNDLE + "/" + selftest["negative"]))
        require(expected_selftest(checked_json(actual, OUTPUT)) == expected, "SELFTEST_MISMATCH")
        result = {"passed": True, "published": False, "profileId": profile["id"],
                  "bundleSha256": plan["bundleSha256"], "planSha256": stamp, "baseImage": image,
                  "offlineInputBytes": copied, "checkedFiles": len(plan["files"]),
                  "dependencies": {name: plan["profileArtifacts"][name] for name in sorted(conda | wheels)},
                  "selfTestSha256": expected}
    return result


def checked_tmpfs(root):
    root = local_directory(root)
    st = root.stat()
    require(st.st_uid == os.getuid() and stat.S_IMODE(st.st_mode) == 0o700, "SCRATCH_NOT_PRIVATE")
    for line in Path("/proc/self/mountinfo").read_text(encoding="utf-8").splitlines():
        mount, filesystem = line.split(" - ", 1)
        fields = mount.split()
        if fields[4] == str(root) and filesystem.split()[0] == "tmpfs":
            limits = os.statvfs(root)
            require({"nosuid", "nodev"} <= set(fields[5].split(",")) and
                    0 < limits.f_blocks * limits.f_frsize <= MAX_TMPFS, "SCRATCH_NOT_BOUNDED")
            return root
    raise Rejected("SCRATCH_NOT_BOUNDED")


class Podman:
    """The sole production execution transport; requires a preconfigured rootless local worker."""
    _base = (PODMAN, "--remote=false")

    @staticmethod
    def _environment():
        home = Path(pwd.getpwuid(os.getuid()).pw_dir)
        runtime = os.environ.get("XDG_RUNTIME_DIR")
        require(home.is_absolute() and runtime and Path(runtime).is_absolute(), "RUNNER_UNAVAILABLE")
        control = home/".config"/"containers"
        for file, expected in ((control/"voglander-runner.conf", ENGINE_CONFIG), (control/"mounts.conf", b"")):
            # Rootless mounts.conf must override system mounts (e.g. subscription secrets).
            require(file.resolve() == file, "RUNNER_CONFIG_UNSAFE")
            try:
                st = file.stat()
                require(stat.S_ISREG(st.st_mode) and st.st_uid in (os.getuid(), 0)
                        and not st.st_mode & 0o022 and st.st_size == len(expected) and file.read_bytes() == expected,
                        "RUNNER_CONFIG_UNSAFE")
            except OSError as ex:
                raise Rejected("RUNNER_CONFIG_UNSAFE") from ex
        return {"PATH": "/usr/bin:/bin", "LC_ALL": "C.UTF-8", "HOME": str(home), "XDG_RUNTIME_DIR": runtime,
                "CONTAINERS_CONF": str(control/"voglander-runner.conf")}

    @staticmethod
    def argv(name, image, bundle, work, phase, command):
        uid, gid = os.getuid(), os.getgid()
        prefix_only = phase == "selftest"
        # Hook search is replaced by an empty platform-created directory (never the bundle).
        hooks = work.parent/"empty-hooks"
        return [
            *Podman._base, f"--hooks-dir={hooks}", "create", "--name", name, "--pull=never", "--network=none",
            "--ipc=private", "--pid=private", "--uts=private", "--cgroupns=private",
            "--userns=keep-id", f"--user={uid}:{gid}", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--cgroups=enabled", "--cpus=1", "--memory=1024m", "--memory-swap=1024m", "--pids-limit=64",
            "--ulimit=nofile=256:256", "--read-only", "--read-only-tmpfs=false",
            "--http-proxy=false", "--image-volume=ignore", "--no-healthcheck", "--log-driver=none", "--stop-timeout=2",
            "--timeout=" + ("35" if prefix_only else "180"), "--tmpfs=/tmp:rw,nodev,nosuid,noexec,size=64m",
            "--workdir=/tmp", "--env=HOME=/tmp", "--env=PATH=/opt/vision/env/bin:/usr/bin:/bin",
            "--env=XDG_CACHE_HOME=/tmp", "--env=CONDA_OFFLINE=true", "--env=CONDA_NO_PLUGINS=true",
            "--env=CONDARC=/opt/vision/condarc", "--env=CONDA_PKGS_DIRS=/opt/vision/pkgs",
            "--env=PIP_CONFIG_FILE=/dev/null", "--env=PIP_NO_INPUT=1", "--env=PIP_NO_INDEX=1",
            "--env=CUDA_VISIBLE_DEVICES=", "--env=NVIDIA_VISIBLE_DEVICES=void",
            "-v", f"{bundle}:{BUNDLE}:ro,nodev,nosuid",
            "-v", (f"{work/'env'}:{WORK}/env:ro,nodev,nosuid" if prefix_only else f"{work}:{WORK}:rw,nodev,nosuid"),
            "--entrypoint=" + command[0], image, *command[1:],
        ]

    def _call(self, args, seconds):
        try:
            with subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                  env=self._environment(), close_fds=True, start_new_session=True) as proc:
                try:
                    deadline = time.monotonic() + seconds
                    result = bytearray()
                    with selectors.DefaultSelector() as selector:
                        selector.register(proc.stdout, selectors.EVENT_READ)
                        while True:
                            left = deadline - time.monotonic()
                            require(left > 0, "EXECUTION_TIMEOUT")
                            require(bool(selector.select(left)), "EXECUTION_TIMEOUT")
                            chunk = os.read(proc.stdout.fileno(), min(65536, OUTPUT + 1 - len(result)))
                            if not chunk:
                                break
                            result.extend(chunk)
                            require(len(result) <= OUTPUT, "OUTPUT_LIMIT")
                    wait = max(0, deadline - time.monotonic())
                    require(proc.wait(timeout=wait) == 0, "EXECUTION_FAILED")
                    return bytes(result)
                except BaseException:
                    if proc.poll() is None:
                        try:
                            os.killpg(proc.pid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                    proc.wait()
                    raise
        except subprocess.TimeoutExpired as ex:
            raise Rejected("EXECUTION_TIMEOUT") from ex
        except OSError as ex:
            raise Rejected("RUNNER_UNAVAILABLE") from ex

    def preflight(self, profile, image):
        require(platform.system() == "Linux" and platform.machine() in ("x86_64", "amd64") and os.getuid() > 0,
                "PLATFORM_NOT_VERIFIED")
        require(Path(PODMAN).is_file() and os.access(PODMAN, os.X_OK), "RUNNER_UNAVAILABLE")
        try:
            result = checked_json(self._call([*self._base, "info", "--format=json"], 8), OUTPUT)
            host = result["host"]
            require(host["security"]["rootless"] is True and host["cgroupVersion"] == "v2"
                    and {"cpu", "memory", "pids"} <= set(host["cgroupControllers"]),
                    "ROOTLESS_LIMITS_UNAVAILABLE")
            info = checked_json(self._call([*self._base, "image", "inspect", image], 8), OUTPUT)
            require(isinstance(info, list) and len(info) == 1 and info[0].get("Os") == "linux"
                    and info[0].get("Architecture") == "amd64" and image in (info[0].get("RepoDigests") or []),
                    "BASE_NOT_LOCAL_OR_MISMATCH")
        except (KeyError, TypeError, AttributeError) as ex:
            raise Rejected("RUNNER_UNAVAILABLE") from ex

    def invoke(self, phase, image, bundle, work, command):
        require(phase in ("conda", "pip-install", "pip-check", "selftest") and command[0] in (CONDA, PYTHON),
                "COMMAND_NOT_ALLOWED")
        path = work.parent/"empty-hooks"
        path.mkdir(exist_ok=True, mode=0o700)
        require(path.is_dir() and not path.is_symlink() and not any(path.iterdir()), "RUNNER_UNAVAILABLE")
        name = "vogr-" + uuid.uuid4().hex
        try:
            self._call(self.argv(name, image, bundle, work, phase, command), 12)
            inspect = checked_json(self._call([*self._base, "container", "inspect", name], 8), OUTPUT)
            self.assert_isolated(inspect, bundle, work, phase)
            return self._call([*self._base, "start", "--attach", name], 42 if phase == "selftest" else 185)
        finally:
            # Also tear down timed-out or failed stages. Never report success if cleanup cannot be confirmed.
            try:
                self._call([*self._base, "rm", "--force", "--ignore", name], 8)
            except Rejected as ex:
                raise Rejected("CLEANUP_FAILED") from ex


    @staticmethod
    def assert_isolated(inspect, bundle, work, phase):
        require(isinstance(inspect, list) and len(inspect) == 1 and isinstance(inspect[0], dict), "ISOLATION_UNVERIFIED")
        host = inspect[0].get("HostConfig")
        mounts = inspect[0].get("Mounts")
        require(isinstance(host, dict) and isinstance(mounts, list)
                and host.get("NetworkMode") == "none" and host.get("Privileged") is False
                and host.get("ReadonlyRootfs") is True and not host.get("Devices")
                and not host.get("CapAdd"), "ISOLATION_UNVERIFIED")
        require(all(isinstance(m, dict) and m.get("Type") in ("bind", "tmpfs") for m in mounts), "ISOLATION_UNVERIFIED")
        # Versions report the explicit tmpfs either here or only in HostConfig.Tmpfs.
        special = [m for m in mounts if m["Type"] == "tmpfs"]
        require(len(special) <= 1 and all(m.get("Destination") == "/tmp" for m in special), "ISOLATION_UNVERIFIED")
        mounts = [m for m in mounts if m["Type"] == "bind"]
        require(all(isinstance(m.get("RW"), bool) for m in mounts), "ISOLATION_UNVERIFIED")
        expected = {(str(bundle), BUNDLE, False)}
        expected.add((str(work/"env"), WORK + "/env", False) if phase == "selftest" else (str(work), WORK, True))
        require(len(mounts) == len(expected)
                and {(m.get("Source"), m.get("Destination"), m["RW"]) for m in mounts} == expected,
                "ISOLATION_UNVERIFIED")


def load_cli(path):
    path = Path(path)
    require(path.is_absolute() and path.resolve(strict=True) == path, "DOCUMENT_NOT_LOCAL")
    opening = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(opening, "rb") as stream:
        info = os.fstat(stream.fileno())
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid in (0, os.getuid())
                and not (info.st_mode & 0o022), "DOCUMENT_NOT_TRUSTED")
        return checked_json(stream.read(JSON_LIMIT + 1))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--policy", required=True)
    parser.add_argument("--plan", required=True)
    parser.add_argument("--bundle-root", required=True)
    parser.add_argument("--scratch-mount", required=True)
    args = parser.parse_args()
    try:
        policy, plan = load_cli(args.policy), load_cli(args.plan)
        result = run_job(policy, plan, args.bundle_root, checked_tmpfs(args.scratch_mount), Podman())
    except Rejected as ex:
        print(json.dumps({"passed": False, "published": False, "code": str(ex)}))
        return 1
    except (OSError, ValueError):
        print(json.dumps({"passed": False, "published": False, "code": "RUNNER_IO_FAILED"}))
        return 1
    print(json.dumps(result, sort_keys=True, separators=(",", ":")))
    return 0


if __name__ == "__main__":
    sys.exit(main())
