import tempfile
import time
from dataclasses import replace
import unittest
from pathlib import Path

from vision import Club, PLUGIN, PLUGINS, scene


class Contracts(unittest.TestCase):
    def test_scenes_are_deterministic_and_have_blank_lead_in(self):
        self.assertEqual(scene('north', 0).tobytes(), scene('north', 0).tobytes())
        self.assertNotEqual(scene('north', 16).tobytes(), scene('south', 16).tobytes())

    def test_disable_and_no_unknown_source(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = Club(Path(tmp))
            self.assertFalse(app.state()['enabled'])
            with self.assertRaises(ValueError):
                app.start('north')
            app.toggle(True)
            self.assertTrue(Club(Path(tmp)).state()['enabled'])
            with self.assertRaises(ValueError):
                app.start('rtsp://external.test/')
            self.assertEqual([], app.search('atlas'))
            with self.assertRaises(ValueError):
                app.search('../atlas')
            self.assertIsNone(app.media('../etc/passwd'))

    def test_completed_run_is_searchable_and_survives_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            model = path / "dummy"
            model.touch()
            plugin = replace(PLUGINS[PLUGIN], artifact=model,
                             capture=lambda src, key, out: out.write_bytes(b"test"),
                             infer=lambda clip: [("atlas", 2., 6., .9)])
            app = Club(path, plugin)
            app.toggle(True)
            run = app.start("north")["id"]
            for _ in range(50):
                if app.search("atlas"):
                    break
                time.sleep(.02)
            again = Club(path, plugin)
            self.assertEqual("一层 · 北侧入口", again.search("阿特拉斯")[0]["zone"])
            self.assertEqual(2., again.search("atlas")[0]["begin"])
            self.assertEqual(b"test", again.media(run).read_bytes())
            self.assertEqual([], again.search("orion"))
