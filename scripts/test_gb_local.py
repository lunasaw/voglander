"""Offline checks for the local GB28181 launcher's fixed ports and restart guards."""
import importlib.util
import os
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("gb_local", Path(__file__).with_name("gb-local.py"))
gb = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gb)


class LocalPortTest(unittest.TestCase):
    @patch.dict(os.environ, GB_LAN_INTERFACE="", VITE_PORT="5666", VITE_NITRO_MOCK="true")
    def test_backend_and_frontend_do_not_fall_back_to_default_ports(self):
        vog, _ = gb.command("vog")
        self.assertIn("--server.port=19818", vog)
        self.assertIn("--local.sip.server.port=19060", vog)
        self.assertIn("--local.sip.client.port=19061", vog)
        self.assertIn(str(gb.VOG / ".gb-local/voglander.jar"), vog)
        web, env = gb.command("web")
        self.assertEqual("19666", web[web.index("--port") + 1])
        self.assertIn("--strictPort", web)
        self.assertEqual("false", env["VITE_NITRO_MOCK"])

    @patch.object(Path, "read_text", return_value="DS_HTTP_PORT=18090\n")
    def test_mismatched_simulator_preset_fails_preflight(self, _read):
        with self.assertRaisesRegex(ValueError, "DS_HTTP_PORT=19090"):
            gb.preflight("sim")

    def test_listener_check_ignores_connections_but_rejects_extra_listeners(self):
        main = "p42\nf5\nPTCP\nn*:19666\nTST=LISTEN\n"
        connection = "f6\nPTCP\nn127.0.0.1:58000->127.0.0.1:19818\nTST=ESTABLISHED\n"
        for extra, valid in [("", True), ("f7\nPUDP\nn*:5060\n", False),
                             ("f8\nPTCP\nn*:5666\nTST=LISTEN\n", False)]:
            with self.subTest(extra=extra):
                result = subprocess.CompletedProcess([], 0, main + connection + extra, "")
                with patch.object(gb.sp, "run", return_value=result):
                    self.assertEqual(valid, gb.check_ports("web", 42, report=False))

    @patch.object(gb.os, "kill")
    def test_restart_does_not_stop_another_process(self, kill):
        with patch.object(gb.sp, "check_output", return_value="p42\nn/another-app\n"), \
                patch.object(gb, "owners", return_value={42}):
            with self.assertRaisesRegex(RuntimeError, "identity changed"):
                gb.stop_owned(42, gb.VOG_PORT, gb.VOG)
        kill.assert_not_called()


if __name__ == "__main__":
    unittest.main()
