import base64
import hashlib
import importlib.util
import json
import pathlib
import socket
import struct
import subprocess
import sys
import tempfile
import time
import types
import unittest
import unittest.mock
from datetime import datetime, timedelta, timezone


ROOT = pathlib.Path(__file__).parents[1]
spec = importlib.util.spec_from_file_location("realtime_worker", ROOT / "realtime_worker.py")
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)


class RuntimeWorkerProtocolTest(unittest.TestCase):
    def setUp(self):
        now = datetime.now(timezone.utc)
        image = b"fixture-image"
        self.job = {
            "protocol": worker.PROTOCOL, "jobId": "job_1", "taskId": "task_1", "executionId": "exec_1",
            "attempt": 1, "frameId": "frame_1", "observedAt": now.isoformat().replace("+00:00", "Z"),
            "fencingToken": 1, "source": {"deviceId": "device_1", "channelId": "channel_1"},
            "orchestration": {"releaseId": "release_1", "graphSha256": "a" * 64},
            "plugin": {"id": worker.PLUGIN_ID, "instanceId": worker.INSTANCE_ID, "version": worker.PLUGIN_VERSION,
                       "bundleSha256": "b" * 64, "profile": worker.PLUGIN_PROFILE,
                       "modelAsset": {"id": "model_1", "sha256": "c" * 64}},
            "input": {"image": {"imageAssetRef": "img_1", "readGrant": "grant_1",
                       "expiresAt": (now + timedelta(seconds=30)).isoformat().replace("+00:00", "Z"),
                       "sha256": hashlib.sha256(image).hexdigest(), "contentType": "image/jpeg",
                       "bytesBase64": base64.b64encode(image).decode()}},
            "params": {"confidenceMin": 0.65},
            "deadlineAt": (now + timedelta(seconds=10)).isoformat().replace("+00:00", "Z"),
        }

    def test_valid_job_reuses_model_and_returns_required_output(self):
        result = worker.execute(self.job)
        self.assertEqual({"hasPerson", "confidence", "imageAssetRef", "observedAt"}, set(result["output"]))
        self.assertEqual("img_1", result["output"]["imageAssetRef"])
        before = len(worker._MODEL_CACHE)
        worker.execute(self.job)
        self.assertEqual(before, len(worker._MODEL_CACHE))

    def test_rejects_path_and_expired_grant_without_negative_result(self):
        invalid = json.loads(json.dumps(self.job))
        invalid["input"]["image"]["imageAssetRef"] = "/tmp/secret"
        with self.assertRaises(worker.Rejected) as error:
            worker.execute(invalid)
        self.assertEqual("PROTOCOL_INVALID", str(error.exception))
        expired = json.loads(json.dumps(self.job))
        expired["input"]["image"]["expiresAt"] = "2020-01-01T00:00:00Z"
        with self.assertRaises(worker.Rejected) as error:
            worker.execute(expired)
        self.assertEqual("GRANT_EXPIRED", str(error.exception))

    def test_rejects_bundle_pin_mismatch(self):
        invalid = json.loads(json.dumps(self.job))
        invalid["plugin"]["id"] = "other.plugin"
        with self.assertRaises(worker.Rejected) as error:
            worker.execute(invalid)
        self.assertEqual("PROTOCOL_INVALID", str(error.exception))

    def test_rejects_untrusted_metadata_and_malformed_dates_without_crashing(self):
        for path, key, bad in [
            (("source",), "extra", "foreign"), (("orchestration",), "graphSha256", "bogus"),
            (("params",), "confidenceMin", True), (("input", "image"), "expiresAt", None),
            (("input", "image"), "contentType", "application/octet-stream"),
            ((), "observedAt", "2020-01-01"), ((), "deadlineAt", 100),
        ]:
            with self.subTest(field=key):
                bad_job = json.loads(json.dumps(self.job))
                parent = bad_job
                for name in path:
                    parent = parent[name]
                parent[key] = bad
                with self.assertRaisesRegex(worker.Rejected, "PROTOCOL_INVALID"):
                    worker.execute(bad_job)

    def test_invalid_model_result_cannot_be_no_person(self):
        fake_image = types.SimpleNamespace(open=lambda stream: types.SimpleNamespace(convert=lambda mode: object()))
        fake_pil = types.SimpleNamespace(Image=fake_image)
        fake_numpy = types.SimpleNamespace(asarray=lambda value: value)
        with unittest.mock.patch.dict(sys.modules, {"numpy": fake_numpy, "PIL": fake_pil, "PIL.Image": fake_image}):
            for results in ([], [types.SimpleNamespace(boxes=None)]):
                fake = types.SimpleNamespace(predict=lambda **kwargs: results)
                with self.assertRaises(worker.Rejected):
                    worker._predict_person(fake, b"fixture", 0.65)

    def test_cpu_and_mps_profile_must_match_and_no_implicit_fixture_is_launched(self):
        for extra in ([], ["--profile", "py311-mps-yolo-pose", "--accelerator", "cpu"]):
            with unittest.mock.patch.object(sys, "argv", ["realtime_worker", "--socket", "/tmp/unused", *extra]), \
                    unittest.mock.patch.object(worker, "serve") as serve:
                with self.assertRaises(SystemExit):
                    worker.main()
                serve.assert_not_called()

    def test_length_prefixed_unix_protocol(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "worker.sock"
            child = subprocess.Popen([sys.executable, str(ROOT / "realtime_worker.py"), "--socket", str(path), "--fixture"],
                                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                for _ in range(100):
                    if path.exists():
                        break
                    time.sleep(0.01)
                self.assertTrue(path.exists())
                # An interrupted/cancelled request cannot take down the only listener.
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as interrupted:
                    interrupted.connect(str(path))
                    interrupted.sendall(struct.pack(">I", 600) + b"{}")
                payload = json.dumps(self.job, separators=(",", ":")).encode()
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as peer:
                    peer.connect(str(path))
                    peer.sendall(struct.pack(">I", len(payload)) + payload)
                    length = struct.unpack(">I", peer.recv(4))[0]
                    body = bytearray()
                    while len(body) < length:
                        body.extend(peer.recv(length - len(body)))
                result = json.loads(body)
                self.assertEqual("SUCCEEDED", result["status"])
                self.assertEqual("job_1", result["jobId"])
            finally:
                child.terminate()
                child.wait(timeout=3)

    def test_mps_ultralytics_path_uses_pinned_model(self):
        image = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        model_bytes = b"pinned-model-fixture"

        class Tensor:
            def __init__(self, values): self.values = values
            def detach(self): return self
            def cpu(self): return self
            def tolist(self): return self.values

        class Boxes:
            cls = Tensor([0])
            conf = Tensor([0.91])
            def __len__(self): return 1

        class FakeModel:
            def to(self, device):
                self.device = device
                return self
            def predict(self, source, device, conf, verbose):
                self.predict_args = (device, conf, verbose)
                return [types.SimpleNamespace(boxes=Boxes())]

        fake_ultralytics = types.SimpleNamespace(YOLO=lambda path: FakeModel())
        fake_numpy = types.SimpleNamespace(asarray=lambda value: value)
        fake_image = types.SimpleNamespace(open=lambda stream: types.SimpleNamespace(convert=lambda mode: object()))
        fake_pil = types.SimpleNamespace(Image=fake_image)
        old = (worker.ACCELERATOR, worker.PLUGIN_PROFILE, worker.MODEL_PATH)
        try:
            with tempfile.TemporaryDirectory() as directory:
                model_path = pathlib.Path(directory) / "yolo26n-pose.pt"
                model_path.write_bytes(model_bytes)
                self.job["plugin"]["profile"] = "py311-mps-yolo-pose"
                self.job["plugin"]["modelAsset"]["sha256"] = hashlib.sha256(model_bytes).hexdigest()
                self.job["input"]["image"]["bytesBase64"] = base64.b64encode(image).decode()
                self.job["input"]["image"]["sha256"] = hashlib.sha256(image).hexdigest()
                with unittest.mock.patch.dict(sys.modules, {"ultralytics": fake_ultralytics, "numpy": fake_numpy,
                                                            "PIL": fake_pil, "PIL.Image": fake_image}):
                    worker.ACCELERATOR = "mps"
                    worker.PLUGIN_PROFILE = "py311-mps-yolo-pose"
                    worker.MODEL_PATH = str(model_path)
                    worker._MODEL_CACHE.clear()
                    result = worker.execute(self.job)
                    instance = next(iter(worker._MODEL_CACHE.values()))
                    self.assertTrue(worker.execute(self.job)["output"]["hasPerson"])
                    self.assertIs(instance, next(iter(worker._MODEL_CACHE.values())))
                self.assertTrue(result["output"]["hasPerson"])
                self.assertAlmostEqual(0.91, result["output"]["confidence"])
                self.assertEqual("mps", result["runtime"]["accelerator"])
        finally:
            worker.ACCELERATOR, worker.PLUGIN_PROFILE, worker.MODEL_PATH = old
            worker._MODEL_CACHE.clear()


if __name__ == "__main__":
    unittest.main()
