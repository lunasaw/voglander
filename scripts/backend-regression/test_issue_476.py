"""The unique JSON block of the approved Apifox document, UTF-8 with final LF."""
import hashlib
import json
from pathlib import Path
import unittest


class CascadeDetailsAssetTest(unittest.TestCase):
    def test_apifox_contract(self):
        raw = Path(__file__).with_name("cascade-476.json").read_bytes()
        self.assertEqual("a6e989efdf3fcf2511965897e9e5002b4f8890a45ad0bbb931cabea9c9e84e4c",
                         hashlib.sha256(raw).hexdigest())
        data = json.loads(raw)
        self.assertEqual("cascade-query-details-476-v2", data["version"])
        binding = data["binding"]
        self.assertEqual(binding["platformId"], data["platform"]["platformId"])
        for request in ("preset", "config"):
            self.assertEqual(binding["cascadeChannelId"], data[request]["deviceId"])
            self.assertEqual(binding["localChannelId"], data["downstream"][request]["deviceId"])
            self.assertEqual(data[request]["sn"], data["expected"][request]["sn"])
        self.assertEqual(data["subscription"]["sn"], data["expected"]["alarm"]["sn"])


if __name__ == "__main__":
    unittest.main()
