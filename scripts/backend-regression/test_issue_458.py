"""Apifox raw business bodies, keyed by scenario suffix (be458:<name>)."""
import hashlib
from pathlib import Path
import unittest


class CaptureContractTest(unittest.TestCase):
    def test_original_apifox_bytes(self):
        folder = Path(__file__).resolve().parent / "capture-458"
        names = ["active", "baseline", "forbidden", "recovered", "stop-ok", "stop-request", "unauth", "zero"]
        self.assertEqual(names, sorted(p.stem for p in folder.glob("*.json")))
        bodies = b"".join((folder / (name + ".json")).read_bytes() for name in names)
        self.assertEqual("afce4606a2caeb2ad8359d47035eb71feb497c2da181930cf107d8a808c893ef",
                         hashlib.sha256(bodies).hexdigest())


if __name__ == "__main__":
    unittest.main()
