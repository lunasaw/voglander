"""Check the sanitized Apifox v4 projection used by #475 in process.

The private export retains endpoint and case IDs, raw scripts and request
order. Project enabled requests with their original template bodies, token
variable names, query values, expected HTTP/business codes and SDP answer.
The script counts below describe the source, not a Newman test result.
"""
import hashlib
import json
from pathlib import Path
import unittest


class StateStepsTest(unittest.TestCase):
    def test_apifox_projection(self):
        raw = Path(__file__).with_name("steps-475.json").read_bytes()
        self.assertEqual("ddb847fb9c1af2f2861d5c2f6270a1b3a900803ae202aedf9af55b4ac2db57de",
                         hashlib.sha256(raw).hexdigest())
        steps = json.loads(raw)
        state = {
            "device": [13],
            "cascade": [6, 8, 9, 12],
            "lab": [*range(3, 10), 12, 13, 15, 16],
            "live": [7, 8],
            "proxy": [13, 14, 15, 16],
        }
        reads = {"cascade": [7], "lab": [11, 14], "live": [3], "proxy": [12]}
        supplemental = {"stock": range(1, 4), "managed": range(1, 20)}
        self.assertEqual(49, len(steps))
        for group, count, checks in ((state, 22, 68), (reads, 5, 15), (supplemental, 22, 77)):
            keys = {f"{name}-{i}" for name, numbers in group.items() for i in numbers}
            self.assertEqual(count, len(keys))
            self.assertEqual(checks, sum(steps[k]["count"] for k in keys))


if __name__ == "__main__":
    unittest.main()
