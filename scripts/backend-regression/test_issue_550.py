"""Offline checks for the interactive follow-up to the P0 contract in #550."""
import json
import os
from pathlib import Path
import tempfile
import unittest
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

    def test_rejects_missing_or_untrusted_weights(self):
        with self.assertRaises(ValueError):
            demo.model([self.root / 'missing'])
        model = self.root / 'yolo26n-pose.pt'
        model.write_bytes(b"not a model")
        with self.assertRaises(ValueError):
            demo.model([model])

    def test_isolated_backend_selection(self):
        command = demo.command(self.root, self.root / "repo")
        self.assertIn("-Duser.home=" + str(self.root), command)
        self.assertIn("-Dtest=io.github.lunasaw.voglander.service.task.VisionMacDemoTest$InteractiveIT#interactive", command)
        self.assertIn("-Dmaven.repo.local=" + str(self.root / "repo"), command)
        self.assertNotIn("-DskipTests", command)
        self.assertEqual(command[-1], "test")


if __name__ == "__main__":
    unittest.main()
