import importlib.util
from pathlib import Path
import hashlib
import subprocess
import tempfile
from unittest.mock import patch
import zipfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("fast_backend", ROOT / "fast-backend.py")
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


def cfg():
    return {
        "name": "vg-fast-check",
        "services": {
            "frontend": {"ports": [{"host_ip": "127.0.0.1", "published": "18191", "target": 8080}]},
            "backend": {"volumes": [{"type": "volume", "source": "app-data", "target": "/data"}]},
            "lab-backend": {"volumes": [{"type": "volume", "source": "lab-app-data", "target": "/data"}]},
        },
        "volumes": {"app-data": {"name": "vg-fast-check_app-data"},
                    "lab-app-data": {"name": "vg-fast-check_lab-app-data"}},
    }


class FastBackendContract(unittest.TestCase):
    def test_valid(self):
        self.assertEqual(m.validate_config(cfg(), "vg-fast-check"), "18191")

    def test_support_dev_stock_without_managed_lab(self):
        c = cfg()
        del c["services"]["lab-backend"]
        self.assertEqual(m.validate_config(c, "vg-fast-check"), "18191")
        self.assertEqual(m.services(c), ("backend",))
        self.assertEqual(set(m.overlay(Path("/tmp/jars"), m.services(c))["services"]), {"backend"})

    def test_disallow_project(self):
        for project in ["voglander-local-e2e", "vg-fast-", "vg-fast-A"]:
            with self.subTest(project=project), self.assertRaises(ValueError):
                m.validate_config(cfg(), project)

    def test_disallow_unsafe_frontend(self):
        for ip, port in [("127.0.0.1", "18080"), ("0.0.0.0", "18191"), ("", "18191")]:
            c = cfg()
            c["services"]["frontend"]["ports"][0].update(host_ip=ip, published=port)
            with self.subTest(ip=ip, port=port), self.assertRaises(ValueError):
                m.validate_config(c, "vg-fast-check")

    def test_disallow_public_media(self):
        c = cfg()
        c["services"]["media"] = {"ports": [{"host_ip": "0.0.0.0", "published": "15361"}]}
        with self.assertRaises(ValueError):
            m.validate_config(c, "vg-fast-check")

    def test_disallow_any_external_volume(self):
        c = cfg()
        c["volumes"]["app-data"].update(external=True)
        with self.assertRaises(ValueError):
            m.validate_config(c, "vg-fast-check")
        c = cfg()
        c["volumes"]["app-data"]["name"] = "voglander-local-e2e_app-data"
        with self.assertRaises(ValueError):
            m.validate_config(c, "vg-fast-check")

    def test_disallow_backend_data_bind(self):
        c = cfg()
        c["services"]["backend"]["volumes"][0]["type"] = "bind"
        with self.assertRaises(ValueError):
            m.validate_config(c, "vg-fast-check")

    def test_no_deps_no_build_scoped(self):
        cmd = m.up_args(180)
        for opt in ("--no-deps", "--no-build", "--force-recreate", "--wait", "--pull"):
            self.assertIn(opt, cmd)
        self.assertEqual(cmd[-2:], ["backend", "lab-backend"])

    def test_overlay_read_only_for_pair(self):
        p = Path("/tmp/vg-fast/sha")
        c = m.overlay(p)
        self.assertEqual(set(c["services"]), {"backend", "lab-backend"})
        for s in c["services"].values():
            self.assertEqual(len(s["volumes"]), 2)
            self.assertTrue(all(x["read_only"] for x in s["volumes"]))
            self.assertEqual(s["volumes"][0]["source"], str(p / "voglander.jar"))
            self.assertEqual(s["volumes"][0]["target"], "/opt/voglander/voglander.jar")

    def test_refuse_remote_context(self):
        with patch.dict(m.os.environ, {"DOCKER_HOST": "tcp://remote:2376", "DOCKER_CONTEXT": ""}):
            with self.assertRaises(ValueError):
                m.verify_local_docker()
        with patch.dict(m.os.environ, {"DOCKER_HOST": "unix:///var/run/docker.sock", "DOCKER_CONTEXT": ""}):
            m.verify_local_docker()

    def test_recover_previous_if_target_fails(self):
        err = subprocess.CalledProcessError(7, "compose")
        with patch.object(m, "apply", side_effect=[err, None]) as run:
            with self.assertRaises(subprocess.CalledProcessError):
                m.change(["candidate"], ["old"], 70)
            self.assertEqual([c.args for c in run.call_args_list], [(["candidate"], 70, m.SERVICES), (["old"], 70, m.SERVICES)])

    def test_stage_preserves_bytes_and_detects_alteration(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sources, state = root / "jars", root / "state"
            sources.mkdir()
            state.mkdir()
            for name in m.JARS:
                with zipfile.ZipFile(sources / name, "w") as z:
                    z.writestr("META-INF/MANIFEST.MF", f"Name: {name}")
            revision, hashes = m.stage(sources, state)
            for name in m.JARS:
                self.assertEqual(hashes[name], hashlib.sha256((sources / name).read_bytes()).hexdigest())
                self.assertEqual((state / revision / name).read_bytes(), (sources / name).read_bytes())
            jar = state / revision / m.JARS[0]
            jar.chmod(0o644)
            jar.write_text("altered")
            with self.assertRaises(ValueError):
                m.stage(sources, state)

    def test_artifact_image_has_no_build_step(self):
        text = (ROOT / "Dockerfile.artifacts").read_text()
        self.assertNotIn("\nRUN ", text)
        self.assertEqual(sum(line.startswith("COPY ") for line in text.splitlines()), 2)


if __name__ == "__main__":
    unittest.main()
