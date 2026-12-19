"""Check the original Apifox request and response bytes for the be456 scenarios."""
import hashlib
import json
from pathlib import Path
import unittest

DIRECTORY = Path(__file__).resolve().parent / "cascade-binding-456"
SHA256 = "0d5998035d37d6044feb3dc21f83512d9651c268f1f076c618f49aa396e0a8dc"


class CascadeContractTest(unittest.TestCase):
    def test_apifox_inputs_and_responses(self):
        # The export is ordered by scenario key (the filename without .json).
        files = sorted(DIRECTORY.glob("*.json"), key=lambda path: path.stem)
        self.assertEqual(14, len(files))
        digest = hashlib.sha256()
        for path in files:
            data = path.read_bytes()
            self.assertIsInstance(json.loads(data), dict)
            digest.update(data)
        self.assertEqual(SHA256, digest.hexdigest())


if __name__ == "__main__":
    unittest.main()
