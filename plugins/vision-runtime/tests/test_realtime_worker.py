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
import unittest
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

    def test_length_prefixed_unix_protocol(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "worker.sock"
            child = subprocess.Popen([sys.executable, str(ROOT / "realtime_worker.py"), "--socket", str(path)],
                                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                for _ in range(100):
                    if path.exists():
                        break
                    time.sleep(0.01)
                self.assertTrue(path.exists())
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


if __name__ == "__main__":
    unittest.main()
