"""Check the full sanitized JSON block from the 477-v1 Apifox contract."""

import hashlib
import json
from pathlib import Path
import unittest


class GbDeviceResultsTest(unittest.TestCase):
    def test_frozen_inputs(self):
        raw = Path(__file__).with_name("steps-477.json").read_bytes()
        self.assertEqual("ee6a19368e0ca7a7354419b3381ba928754435de7e4f84fcfdbed9eb1f5ed699",
                         hashlib.sha256(raw).hexdigest())
        cases = json.loads(raw)
        self.assertEqual("477-v1", cases["version"])
        inputs = cases["events"]
        self.assertEqual(7, len(inputs))
        targets = {(e["type"], e["payload"]["deviceId"], e["timestampMs"]) for e in inputs}
        self.assertEqual(7, len(targets))
        detail = cases["http"]["full"]["body"]["data"]
        rows = json.loads(detail["extend"])["gb28181EventResults"]
        self.assertEqual(sorted(targets), [(r["type"], r["targetId"], r["timestampMs"]) for r in rows])
        self.assertNotIn("private-marker", detail["extend"])
        self.assertEqual({"legacy", "full", "member", "device", "upgrade", "anonymous", "missing"},
                         set(cases["http"]))


if __name__ == "__main__":
    unittest.main()
