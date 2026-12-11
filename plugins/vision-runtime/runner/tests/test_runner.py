import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

RUNNER = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RUNNER))
import offline_runner as app


class FakeEngine:
    def __init__(self, output=None, error=None):
        self.calls = []
        self.output = output
        self.error = error

    def preflight(self, profile, image):
        self.calls.append(("preflight", profile, image))

    def invoke(self, phase, image, bundle, work, command):
        self.calls.append((phase, tuple(command)))
        if phase == "conda":
            assert not (work / "env").exists()
            assert not any((work / "pkgs").iterdir())
            assert (work / "explicit.txt").read_text() == "@EXPLICIT\nfile:///run/vision/bundle/rt/conda-pkgs/python-3.11-linux.tar.bz2\n"
            (work / "env").mkdir()
        if phase == self.error:
            raise app.Rejected("EXECUTION_FAILED")
        if phase == "selftest":
            return self.output
        return b""


class RunnerTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        root = Path(self.folder.name)
        self.bundle = root / "bundle"
        self.scratch = root / "scratch"
        self.scratch.mkdir()
        self.expected = (RUNNER / "fixtures/expected.json").read_bytes()
        self.files = {
            "app/selftest.py": (RUNNER / "fixtures/selftest.py").read_bytes(),
            "samples/positive.json": (RUNNER / "fixtures/positive.json").read_bytes(),
            "samples/negative.json": (RUNNER / "fixtures/negative.json").read_bytes(),
            "samples/expected.json": self.expected,
            "rt/conda-pkgs/python-3.11-linux.tar.bz2": b"NOT A PACKAGE OR REAL CONDA EXECUTION",
            "rt/explicit.txt": b"@EXPLICIT\nrt/conda-pkgs/python-3.11-linux.tar.bz2\n",
            "rt/pip.lock": b"",
        }
        for name, data in self.files.items():
            p = self.bundle / name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(data)
        self.index = {k: hashlib.sha256(v).hexdigest() for k, v in self.files.items()}
        self.artifacts = {key: value for key, value in self.index.items() if key.startswith(("rt/conda-pkgs/", "rt/wheelhouse/"))}
        self.profile = {
            "id": "fixture-cpu", "baseProfile": "python311-cpu", "platform": "linux/amd64",
            "accelerator": "cpu", "condaSubdir": "linux-64", "explicitLocal": "rt/explicit.txt",
            "pipLock": "rt/pip.lock", "condaPackages": "rt/conda-pkgs", "wheelhouse": "rt/wheelhouse",
        }
        self.plan = {
            "bundleSha256": "a" * 64, "profileId": "fixture-cpu", "files": self.index,
            "profileArtifacts": self.artifacts,
            "manifest": {"runtimes": [self.profile], "selfTest": {
                "entrypoint": "app.selftest", "positive": "samples/positive.json",
                "negative": "samples/negative.json", "expected": "samples/expected.json"}},
        }
        self.policy = {
            "baseProfiles": {"python311-cpu": {
                "image": "localhost/voglander/vision-python311@sha256:" + "b" * 64,
                "dependencies": [self.artifacts["rt/conda-pkgs/python-3.11-linux.tar.bz2"]],
            }},
            "approvedPlans": {app.sha_json(self.plan): "a" * 64},
        }

    def authorize_modified_test_plan(self):
        self.policy["approvedPlans"] = {app.sha_json(self.plan): "a" * 64}

    def test_control_plane_rehashes_and_releases_ephemeral_prefix(self):
        fake = FakeEngine(self.expected)
        result = app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
        self.assertTrue(result["passed"])
        self.assertFalse(result["published"])
        self.assertEqual([phase for phase, *_ in fake.calls], ["preflight", "conda", "pip-check", "selftest"])
        self.assertFalse(list(self.scratch.iterdir()))

    def test_denied_plan_tampered_file_symlink_and_gpu_fail_before_worker(self):
        fake = FakeEngine(self.expected)
        self.plan["bundleSha256"] = "c" * 64
        with self.assertRaisesRegex(app.Rejected, "PLAN_NOT_APPROVED"):
            app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
        self.plan["bundleSha256"] = "a" * 64
        p = self.bundle / "samples/positive.json"
        p.write_text("tampered")
        with self.assertRaisesRegex(app.Rejected, "ARTIFACT_MISMATCH"):
            app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
        p.unlink()
        p.symlink_to(self.bundle / "samples/negative.json")
        with self.assertRaisesRegex(app.Rejected, "ARTIFACT_INVALID"):
            app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
        self.profile["accelerator"] = "cuda"
        self.authorize_modified_test_plan()
        with self.assertRaisesRegex(app.Rejected, "GPU_NOT_VERIFIED"):
            app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
        self.assertEqual(fake.calls, [])

    def test_false_result_or_process_error_cannot_pass(self):
        for fake in (FakeEngine(b'{"positive":[],"negative":[]}'), FakeEngine(error="conda")):
            with self.assertRaises(app.Rejected):
                app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
            self.assertFalse(list(self.scratch.iterdir()))

    def test_dependency_approval_and_explicit_lock_are_independent(self):
        fake = FakeEngine(self.expected)
        self.policy["baseProfiles"]["python311-cpu"]["dependencies"] = []
        with self.assertRaisesRegex(app.Rejected, "DEPENDENCY_NOT_APPROVED"):
            app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
        self.policy["baseProfiles"]["python311-cpu"]["dependencies"] = [next(iter(self.artifacts.values()))]
        p = self.bundle/"rt/explicit.txt"
        p.write_bytes(b"@EXPLICIT\nhttps://invalid.example/python.tar.bz2\n")
        self.index["rt/explicit.txt"] = hashlib.sha256(p.read_bytes()).hexdigest()
        self.authorize_modified_test_plan()
        with self.assertRaisesRegex(app.Rejected, "CONDA_LOCK_INVALID"):
            app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
        self.assertFalse(fake.calls)

    def test_inspection_refuses_injected_hosts_or_network(self):
        mounts = [
            {"Type":"bind","Source":str(self.bundle),"Destination":app.BUNDLE,"RW":False},
            {"Type":"bind","Source":str(self.scratch/"env"),"Destination":app.WORK+"/env","RW":False},
            {"Type":"tmpfs","Destination":"/tmp","RW":True},
        ]
        host = {"NetworkMode":"none","Privileged":False,"ReadonlyRootfs":True}
        result = [{"HostConfig":host, "Mounts":mounts}]
        app.Podman.assert_isolated(result, self.bundle, self.scratch, "selftest")
        mounts.append({"Type":"bind","Source":"/run/podman/podman.sock","Destination":"/run/engine.sock","RW":False})
        with self.assertRaisesRegex(app.Rejected, "ISOLATION_UNVERIFIED"):
            app.Podman.assert_isolated(result, self.bundle, self.scratch, "selftest")
        mounts.pop()
        host["NetworkMode"] = "host"
        with self.assertRaisesRegex(app.Rejected, "ISOLATION_UNVERIFIED"):
            app.Podman.assert_isolated(result, self.bundle, self.scratch, "selftest")

    def test_staging_rejects_hardlinks_and_overlapping_paths(self):
        fake = FakeEngine(self.expected)
        os.link(self.bundle/"samples/positive.json", self.bundle/"samples/extra.json")
        with self.assertRaisesRegex(app.Rejected, "ARTIFACT_INVALID"):
            app.run_job(self.policy, self.plan, self.bundle, self.scratch, fake)
        with self.assertRaisesRegex(app.Rejected, "ROOTS_OVERLAP"):
            app.run_job(self.policy, self.plan, self.bundle, self.bundle/"samples", fake)

    def test_offline_fixture_uses_expected_output(self):
        f = RUNNER / "fixtures"
        cmd = [sys.executable, "-I", str(f/"selftest.py"), "--positive", str(f/"positive.json"),
               "--negative", str(f/"negative.json")]
        actual = subprocess.check_output(cmd, timeout=5)
        self.assertEqual(json.loads(actual), json.loads(self.expected))

    def test_container_arguments_do_not_inherit_mapped_resources(self):
        with mock.patch.object(app.os, "getuid", return_value=1000), mock.patch.object(app.os, "getgid", return_value=1000):
            cmd = app.Podman.argv("vogr-test", self.policy["baseProfiles"]["python311-cpu"]["image"],
                                 self.bundle, self.scratch, "selftest", ("/opt/vision/env/bin/python", "-I"))
        for flag in ("--network=none", "--pull=never", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--user=1000:1000"):
            self.assertIn(flag, cmd)
        self.assertNotIn("--privileged", cmd)
        self.assertNotIn("--device", " ".join(cmd))
        self.assertNotIn("podman.sock", " ".join(cmd))
        self.assertIn(str(self.scratch/"env") + ":/opt/vision/env:ro,nodev,nosuid", cmd)


if __name__ == "__main__":
    unittest.main()
