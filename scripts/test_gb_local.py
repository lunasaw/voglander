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
    @patch.object(gb, "lan_ip", return_value="192.0.2.10")
    @patch.dict(os.environ)
    def test_local_cascade_uses_real_details_unless_disabled(self, _lan):
        key = "VOGLANDER_CASCADE_QUERY_DETAILS_ENABLED"
        os.environ.pop(key, None)
        self.assertEqual(gb.command("vog")[1][key], "true")
        os.environ[key] = "false"
        self.assertEqual(gb.command("vog")[1][key], "false")

    @patch.object(gb, "lan_ip", return_value="192.0.2.10")
    @patch.dict(os.environ, LOCAL_SIP_CLIENT_DOMAIN="")
    def test_client_advertises_lan_or_explicit_address_without_changing_binding(self, _lan):
        args, _ = gb.command("vog")
        self.assertIn("--local.sip.client.domain=192.0.2.10", args)
        self.assertIn("--sip.client.listen-ip=0.0.0.0", args)
        os.environ["LOCAL_SIP_CLIENT_DOMAIN"] = "192.0.2.20"
        self.assertIn("--local.sip.client.domain=192.0.2.20", gb.command("vog")[0])

    @patch.dict(os.environ, GB_LAN_INTERFACE="")
    def test_local_sqlite_serializes_concurrent_registration_writes(self):
        key = "SPRING_DATASOURCE_DYNAMIC_DATASOURCE_MASTER_URL"
        os.environ.pop(key, None)
        _, env = gb.command("vog")
        self.assertEqual(env[key], "jdbc:sqlite:app.db?journal_mode=WAL&busy_timeout=5000&foreign_keys=on&transaction_mode=IMMEDIATE")
        os.environ[key] = "jdbc:sqlite:custom.db"
        self.assertEqual(gb.command("vog")[1][key], "jdbc:sqlite:custom.db")

    @patch.dict(os.environ, GB_LAN_INTERFACE="", DS_GB_LAB_PORT="5060", DS_GB_LAB_PORTS="5060,5061")
    def test_baseline_is_isolated_from_the_actual_voglander_target(self):
        _, sim = gb.command("sim")
        peer, _ = gb.command("sim-lab")
        self.assertNotIn("DS_GB_LAB_PORTS", sim)
        self.assertEqual("20060", sim["DS_GB_LAB_PORT"])
        self.assertNotEqual(str(gb.SIP_SERVER), sim["DS_GB_LAB_PORT"])
        self.assertEqual(peer[-4:-2], ["20060", "20061"])
        self.assertEqual(sim["DEVICE_SIMULATOR_SIP_PASSWORD_FILE"], peer[-1])
        self.assertIn(int(sim["DS_BASELINE_ONVIF_PORT"]) + 31, gb.BASELINE_ONVIF)
        self.assertEqual(int(sim["DS_BASELINE_RTSP_PORT"]), gb.BASELINE_ONVIF[-1])
        self.assertTrue(set(gb.BASELINE_ONVIF).isdisjoint(gb.SIM_LISTENERS))

    def test_release_and_known_local_bundles_pass_before_restart(self):
        snapshot = "1.8.13-event-v1-SNAPSHOT"
        release = gb.sip_release()
        self.assertNotEqual(release, "1.8.14")
        for mode, common, sdk in [("release", release, release), ("workspace", release, release),
                                  ("pinned", snapshot, "1.8.13"), (None, snapshot, snapshot),
                                  (None, "1.8.14", "1.8.14")]:
            with self.subTest(mode=mode, common=common):
                jars = [f"BOOT-INF/lib/{name}-{common if name == 'sip-common' else sdk}.jar"
                        for name in gb.SIP_MODULES]
                gb.check_sip_bundle(jars)
                gb.check_sip_bundle(jars, mode)
                with self.assertRaisesRegex(RuntimeError, "SIP"):
                    gb.check_sip_bundle(jars, "pinned" if sdk == release else "release")

    def test_missing_mixed_and_duplicate_sdk_jars_block_restart(self):
        release = gb.sip_release()
        jars = [f"BOOT-INF/lib/{name}-{release}.jar" for name in gb.SIP_MODULES]
        for files in (jars[1:], jars[:-1] + [jars[-1].replace(release, "1.8.13")],
                      jars + [jars[0]], jars + ["BOOT-INF/lib/gb28181-server-1.8.13.jar"]):
            with self.subTest(files=files), self.assertRaisesRegex(RuntimeError, "SIP"):
                gb.check_sip_bundle(files)

    @patch.dict(os.environ, GB_LAN_INTERFACE="", VITE_PORT="5666", VITE_NITRO_MOCK="true")
    def test_backend_and_frontend_do_not_fall_back_to_default_ports(self):
        vog, _ = gb.command("vog")
        self.assertIn("--server.port=19818", vog)
        self.assertIn("--local.sip.server.port=19060", vog)
        self.assertIn("--local.sip.client.port=19061", vog)
        self.assertIn("--voglander.gb-talk.port-range=33200-33215", vog)
        self.assertIn("--voglander.gb-talk.bind-ip=127.0.0.1", vog)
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

    def test_talk_channels_are_opt_in_and_strictly_paired(self):
        with patch.object(Path, "is_file", return_value=False):
            self.assertEqual("", gb.simulator_talk_channels())
        first, second = "1" * 20 + "/" + "2" * 20, "3" * 20 + "/" + "4" * 20
        with patch.object(Path, "is_file", return_value=True):
            with patch.object(Path, "read_text", return_value=f"{first}\n{second}\n"):
                self.assertEqual(f"{first},{second}", gb.simulator_talk_channels())
            with patch.object(Path, "read_text", return_value=f"{first}/*"):
                with self.assertRaisesRegex(RuntimeError, "expected deviceId/channelId"):
                    gb.simulator_talk_channels()

    def test_voglander_accepts_only_the_talk_udp_range(self):
        main = "p42\n" + "".join(f"f{n}\nPTCP\nn*:{n}\nTST=LISTEN\n" for n in (19818, 19060, 19061))
        main += "f4\nPUDP\nn*:19060\nf5\nPUDP\nn*:19061\n"
        child = "p43\n" + "".join(f"f{n}\nPTCP\nn*:{n}\nTST=LISTEN\n" for n in (21000, 21935, 28000, 28082, 28554))
        child += "f4\nPUDP\nn*:21000\nf5\nPUDP\nn*:28000\n"
        for proto, port, valid in [("UDP", 33200, True), ("UDP", 33215, True), ("UDP", 33216, False),
                                   ("UDP", 33199, False), ("TCP", 33200, False)]:
            with self.subTest(proto=proto, port=port):
                socket = f"f7\nP{proto}\nn127.0.0.1:{port}\n" + ("TST=LISTEN\n" if proto == "TCP" else "")
                results = [subprocess.CompletedProcess([], 0, data, "") for data in (main + socket, "43\n", child)]
                with patch.object(gb.sp, "run", side_effect=results):
                    self.assertEqual(valid, gb.check_ports("vog", 42, report=False))

    @patch.object(gb.os, "kill")
    def test_restart_does_not_stop_another_process(self, kill):
        with patch.object(gb.sp, "check_output", return_value="p42\nn/another-app\n"), \
                patch.object(gb, "owners", return_value={42}):
            with self.assertRaisesRegex(RuntimeError, "identity changed"):
                gb.stop_owned(42, gb.VOG_PORT, gb.VOG)
        kill.assert_not_called()


if __name__ == "__main__":
    unittest.main()
