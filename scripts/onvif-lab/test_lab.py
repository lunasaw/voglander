"""Run local protocol integration: python3 -m unittest discover -s scripts/onvif-lab."""
import json
import os
import select
import socket
import subprocess
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent
MAIN = "rtsp://127.0.0.1:18554/live/main"
SUB = "rtsp://127.0.0.1:18554/live/sub"


class LabTest(unittest.TestCase):
    def setUp(self):
        self.env = {**os.environ, "ONVIF_LAB_PASSWORD": "lab-only-test"}
        self.server = subprocess.Popen(
            [sys.executable, str(ROOT / "server.py"), "--main-rtsp", MAIN, "--sub-rtsp", SUB, "--username", "fixture"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, encoding="utf-8", env=self.env,
        )
        self.addCleanup(self.stop)
        self.assertTrue(select.select([self.server.stdout], [], [], 5)[0], "server did not send ready event")
        self.ready = json.loads(self.server.stdout.readline())

    def stop(self):
        self.server.terminate()
        try:
            self.server.wait(4)
        except subprocess.TimeoutExpired:
            self.server.kill()
            self.server.wait()
        self.server.stdout.close()

    def call(self, *args, password=None):
        env = self.env if password is None else {**self.env, "ONVIF_LAB_PASSWORD": password}
        return subprocess.run([sys.executable, str(ROOT / "client.py"), *args], env=env, check=False,
                              capture_output=True, text=True, timeout=8)

    def test_full_discovery_auth_and_two_profiles(self):
        address = self.ready["discovery"]
        found = self.call("discover", "--host", address["host"], "--port", str(address["port"]), "--timeout", ".2")
        self.assertEqual(found.returncode, 0, found.stderr)
        self.assertEqual(json.loads(found.stdout)["devices"][0]["endpoint"], self.ready["endpoint"])
        bad = self.call("inspect", "--endpoint", self.ready["endpoint"], "--username", "fixture", password="wrong")
        self.assertEqual(bad.returncode, 2)
        self.assertIn("authentication rejected", bad.stderr)
        ok = self.call("inspect", "--endpoint", self.ready["endpoint"], "--username", "fixture")
        self.assertEqual(ok.returncode, 0, ok.stderr)
        results = json.loads(ok.stdout)
        self.assertEqual(results["device"]["Model"], "Synthetic Camera")
        self.assertEqual([(p["token"], p["uri"], p["width"]) for p in results["profiles"]],
                         [("main", MAIN, "640"), ("sub", SUB, "320")])
        event_list = [json.loads(self.server.stdout.readline()) for _ in range(7)]
        self.assertEqual(event_list[0]["event"], "discovery")
        self.assertFalse(event_list[1]["success"])
        self.assertEqual([x["operation"] for x in event_list[2:]],
                         ["GetDeviceInformation", "GetServices", "GetProfiles", "GetStreamUri", "GetStreamUri"])
        self.assertNotIn("lab-only-test", str(event_list))

    def test_selected_profile_and_missing_profile(self):
        ok = self.call("inspect", "--endpoint", self.ready["endpoint"], "--username", "fixture", "--profile", "sub")
        self.assertEqual(ok.returncode, 0, ok.stderr)
        self.assertEqual([p["uri"] for p in json.loads(ok.stdout)["profiles"]], [SUB])
        fault = self.call("inspect", "--endpoint", self.ready["endpoint"], "--username", "fixture", "--profile", "other")
        self.assertEqual(fault.returncode, 2)
        self.assertIn("No matching", fault.stderr)

    def test_discovery_no_response_is_empty_and_does_not_scan(self):
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.bind(("127.0.0.1", 0))
            empty = self.call("discover", "--port", str(sock.getsockname()[1]), "--timeout", ".1")
        self.assertEqual(json.loads(empty.stdout), {"devices": []})

    def test_public_addresses_are_rejected(self):
        bad = self.call("inspect", "--endpoint", "http://8.8.8.8/onvif/device_service")
        self.assertEqual(bad.returncode, 2)
        self.assertIn("explicitly isolated private", bad.stderr)


if __name__ == "__main__":
    unittest.main()
