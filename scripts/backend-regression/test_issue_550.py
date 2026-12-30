"""Offline checks for the interactive follow-up to the P0 contract in #550."""
import hashlib
import io
import json
import os
import pickle
import subprocess
from pathlib import Path
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import vision_mac as demo


class VisionMac(unittest.TestCase):
    def setUp(self):
        location = tempfile.TemporaryDirectory()
        self.addCleanup(location.cleanup)
        self.root = Path(location.name)
        self.device = self.root / "device.12345678"
        self.device.mkdir(mode=0o700)
        (self.device / "secret").write_text("fixture")
        (self.root / "current").write_text(self.device.name + "\n")
        self.info = dict(demo="vision-mac-v1", host="127.0.0.1", httpPort=12345, consolePort=19090,
                         rtspPort=12346, apiUrl="http://127.0.0.1:12345", secretFile=str(self.device / "secret"),
                         stream="vision-D1-C1-1234abcd", streamUrl="rtsp://127.0.0.1:12346/live/vision-D1-C1-1234abcd",
                         sceneId="S1", deviceId="D1", channelId="C1", pid=os.getpid(), material="present",
                         sourceSha256=demo.PRESENT)
        self.save()

    def save(self):
        (self.device / "ready.json").write_text(json.dumps(self.info))

    def test_accepts_only_the_private_local_publisher(self):
        self.assertEqual(demo.publisher(self.root), self.device)
        for field, value in [('apiUrl', 'http://other:12345'), ('streamUrl', 'rtsp://elsewhere/live/x'),
                             ('material', 'absent'), ('sourceSha256', 'wrong'), ('secretFile', '/tmp/key'),
                             ('channelId', 'C2'), ('pid', -1), ('demo', 'another')]:
            with self.subTest(field=field), patch.dict(self.info, {field: value}):
                self.save()
                with self.assertRaises(ValueError):
                    demo.publisher(self.root)
        self.save()
        (self.root / "current").write_text("../other")
        with self.assertRaises(ValueError):
            demo.publisher(self.root)

    def checkpoint(self, version="8.3.222"):
        data = io.BytesIO()
        with zipfile.ZipFile(data, "w") as archive:
            archive.writestr("best/data.pkl", pickle.dumps({"version": version}, protocol=2))
        raw = data.getvalue()
        pin = patch.object(demo.chain, "MODEL_SHA", hashlib.sha256(raw).hexdigest())
        pin.start()
        self.addCleanup(pin.stop)
        return raw

    def test_reuses_verified_local_model_without_network(self):
        target = self.root / "yolo/yolo26n-pose.pt"
        existing = self.root / ".voglander/vision-p0/artifacts/yolo26n-pose.pt"
        existing.parent.mkdir(parents=True)
        existing.write_bytes(self.checkpoint())
        with (patch.object(demo, "ROOT", self.root / "voglander"), patch.object(Path, "home", return_value=self.root),
              patch.object(demo.sys, "argv", ["vision_mac.py", "--prepare-model"]),
              patch.object(demo.sys, "stdout", new_callable=io.StringIO) as output,
              patch.object(os, "chdir"), patch.object(os, "umask"),
              patch.object(demo.subprocess, "run") as fetch, patch.object(demo, "publisher") as publisher):
            demo.main()
            self.assertEqual(output.getvalue(), f"{existing}\n")
            fetch.assert_not_called()
            publisher.assert_not_called()
        self.assertFalse(target.parent.exists())

    def test_downloads_pinned_release_once_and_reuses_it(self):
        target = self.root / "yolo/yolo26n-pose.pt"
        raw = self.checkpoint()

        def fetch(command, *, stdout, env, **kwargs):
            self.assertFalse(target.exists())
            self.assertEqual(command[-1], "https://github.com/ultralytics/assets/releases/download/v8.4.0/yolo26n-pose.pt")
            self.assertNotIn("https_proxy", env)
            stdout.write(raw)
            return subprocess.CompletedProcess(command, 0)

        with (patch.object(demo, "ROOT", self.root / "voglander"), patch.object(Path, "home", return_value=self.root),
              patch.dict(os.environ, {"https_proxy": "http://other.invalid"}),
              patch.object(demo.subprocess, "run", side_effect=fetch) as curl):
            self.assertEqual(demo.model(demo.weight_paths()), target)
            self.assertEqual(demo.model(demo.weight_paths()), target)
            self.assertEqual(curl.call_count, 1)
        self.assertEqual(target.read_bytes(), raw)
        self.assertEqual(target.stat().st_mode & 0o777, 0o600)
        self.assertEqual(list(target.parent.iterdir()), [target])

    def test_rejects_untrusted_model_or_wrong_checkpoint_version(self):
        target = self.root / "yolo26n-pose.pt"
        with patch.object(demo.subprocess, "run") as fetch:
            target.write_bytes(b"unverified")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                demo.model([target])
            self.assertEqual(target.read_bytes(), b"unverified")
            target.write_bytes(self.checkpoint("8.3.221"))
            with self.assertRaisesRegex(ValueError, "版本"):
                demo.model([target])
            target.unlink()
            target.symlink_to(self.root / "missing")
            with self.assertRaises(ValueError):
                demo.model([target])
            fetch.assert_not_called()

    def test_download_failures_leave_no_partial_file(self):
        target = self.root / "yolo/yolo26n-pose.pt"

        def corrupt(command, *, stdout, **kwargs):
            stdout.write(b"partial or html")
            return subprocess.CompletedProcess(command, 0)

        with patch.object(demo.subprocess, "run", side_effect=corrupt):
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                demo.model([target])
        self.assertEqual(list(target.parent.iterdir()), [])
        with patch.object(demo.subprocess, "run", return_value=subprocess.CompletedProcess([], 28)) as curl:
            with self.assertRaises(RuntimeError):
                demo.model([target])
            self.assertEqual(curl.call_count, 2)
            for variable in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY"):
                proxy = curl.call_args.kwargs["env"]
                self.assertEqual(proxy[variable], proxy[variable.lower()])
                self.assertIn("127.0.0.1:7890", proxy[variable])
        self.assertEqual(list(target.parent.iterdir()), [])

    def test_first_valid_writer_wins_and_retry_discards_partial_data(self):
        target = self.root / "yolo/yolo26n-pose.pt"
        raw = self.checkpoint()

        def fetch(command, *, stdout, env, **kwargs):
            if "HTTPS_PROXY" not in env:
                stdout.write(b"partial" * 100)
                return subprocess.CompletedProcess(command, 18)
            stdout.write(raw)
            target.write_bytes(raw)
            self.original_inode = target.stat().st_ino
            return subprocess.CompletedProcess(command, 0)

        with patch.object(demo.subprocess, "run", side_effect=fetch):
            self.assertEqual(demo.model([target]), target)
        self.assertEqual(target.stat().st_ino, self.original_inode)
        self.assertEqual(list(target.parent.iterdir()), [target])

    def test_demo_uses_maven_directly_without_a_checkout_or_sdk_marker(self):
        with (patch.object(demo, 'publisher', return_value=self.device),
              patch.object(demo.chain, 'prepare_worker'), patch.object(demo, 'serve') as serve,
              patch.object(demo.subprocess, 'run', side_effect=AssertionError('unexpected build')) as command, patch.dict(os.environ),
              patch.object(demo.tempfile, 'mkdtemp', return_value=str(self.root))):
            demo.launch(self.root, self.device, self.root / 'yolo26n-pose.pt')
            command.assert_not_called()
            self.assertEqual(len(os.environ["MAC_DEMO_ZLM_SECRET"]), 64)
            serve.assert_called_once_with(self.root, self.device, self.root / 'maven')

    def test_platform_zlm_checks_tcp_and_udp_without_touching_other_services(self):
        with patch.object(demo.socket, 'socket') as socket:
            bind = socket.return_value.__enter__.return_value.bind
            demo.check_media_ports()
            self.assertEqual([call.args[0][1] for call in bind.call_args_list],
                             [28082, 28554, 21935, 21000, 21000, 28000, 28000])
            bind.side_effect = OSError("in use")
            with self.assertRaisesRegex(ValueError, '28082'):
                demo.check_media_ports()

    def test_isolated_backend_selection(self):
        command = demo.command(self.root, self.root / "repo")
        self.assertIn("-Duser.home=" + str(self.root), command)
        self.assertIn("-Dtest=io.github.lunasaw.voglander.service.task.VisionMacDemoTest$InteractiveIT#interactive", command)
        self.assertIn("-Dmaven.repo.local=" + str(self.root / "repo"), command)
        self.assertNotIn("-DskipTests", command)
        self.assertEqual(command[-1], "test")


if __name__ == "__main__":
    unittest.main()
