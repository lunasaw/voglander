"""Verify the byte-preserving Apifox request exports consumed by MockMvc."""
import hashlib
import json
from pathlib import Path
import unittest

DIRECTORY = Path(__file__).resolve().parent / "zlm-flow"
CONTRACT = "e1807a1f370070e6cfe391349ad2a4959ecf47c066c4a9a86a836e4b5a47fd3c"
EXPORTS = {
    9185265: (13, "182d1409513b9fc290646b48477e47336181503ec7e4246cceb9770615a04a57"),
    9185429: (15, "f15e9682320ead15d852a3b9cec9752f910e35815e6dcfbe103405e35e2d9d04"),
}


def export(source):
    """Extract only the original request strings. The private source also holds scripts and IDs."""
    data = Path(source).read_bytes()
    if hashlib.sha256(data).hexdigest() != CONTRACT:
        raise ValueError("unexpected Apifox contract")
    for scenario in json.loads(data):
        key = scenario["id"]
        count, digest = EXPORTS[key]
        bodies = [step["httpApiCase"]["requestBody"]["data"] for step in scenario["steps"]]
        output = (json.dumps(bodies, ensure_ascii=False, indent=2) + "\n").encode()
        if len(bodies) != count or hashlib.sha256(output).hexdigest() != digest:
            raise ValueError("unexpected request bytes or order")
        (DIRECTORY / f"requests-{key}.json").write_bytes(output)


class FlowContractTest(unittest.TestCase):
    def test_apifox_inputs_keep_exact_bytes_and_order(self):
        for scenario, (count, digest) in EXPORTS.items():
            data = (DIRECTORY / f"requests-{scenario}.json").read_bytes()
            self.assertEqual(digest, hashlib.sha256(data).hexdigest())
            self.assertEqual(count, len(json.loads(data)))
            for body in json.loads(data):
                self.assertIsInstance(json.loads(body), dict)


if __name__ == "__main__":
    unittest.main()
