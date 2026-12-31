"""Offline handoff from the private Mac publisher to the interactive Maven process."""
import hashlib
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import DEFAULT, Mock, patch

import vision_mac as demo


PERSON = "VOGLANDER_VISIONRUNTIME_TRIAL_PERSONJPEG"
EMPTY = "VOGLANDER_VISIONRUNTIME_TRIAL_EMPTYJPEG"


class VisionMacTrial(unittest.TestCase):
    def setUp(self):
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        self.home = Path(home.name)
        self.device = self.home / ".voglander/vision-mac/device.12345678"
        self.device.mkdir(mode=0o700, parents=True)
        self.person = self.device / "person-present.jpg"
        self.empty = self.device / "person-absent.jpg"
        self.person.write_bytes(b"fixed person")
        self.empty.write_bytes(b"fixed empty")
        (self.device / "present.jpg").write_bytes(b"live")
        (self.device / "absent.jpg").write_bytes(b"live")

    def start(self, person=b"fixed person"):
        # Exercise main's environment cleanup and the actual child selection, stopping before Maven.
        run = Path(tempfile.mkdtemp(dir=self.home))
        aliases = ("PERSON_JPEG", "ABSENT_JPEG", "voglander.vision-runtime.trial.person-jpeg",
                   "voglander.vision-runtime.trial.empty-jpeg", "voglander_visionruntime_trial_emptyjpeg")
        stale = {key: "/old/input.jpg" for key in (PERSON, EMPTY, "CHAIN_DIR", *aliases)}
        with (patch.dict(os.environ, stale | {"PATH": "/bin"}, clear=True),
              patch.multiple(os, chdir=DEFAULT, umask=DEFAULT),
              patch.multiple(demo.sys, argv=["vision_mac.py"], version_info=(3, 11)),
              patch.multiple(demo.platform, system=lambda: "Darwin", machine=lambda: "arm64"),
              patch.object(demo.shutil, "which"), patch.object(Path, "home", return_value=self.home),
              patch.object(demo.tempfile, "mkdtemp", return_value=str(run)),
              patch.object(demo.subprocess, "check_output", return_value="/jdk"), patch.object(demo.socket, "socket"),
              patch.multiple(demo, publisher=Mock(return_value=self.device), model=Mock(return_value=run / "model"),
                             local_redis=DEFAULT, PRESENT=hashlib.sha256(person).hexdigest(),
                             ABSENT=hashlib.sha256(b"fixed empty").hexdigest()),
              patch.object(demo.chain, "prepare_worker"),
              patch.object(demo.sys, "stderr", new_callable=io.StringIO) as warnings,
              patch.object(demo.sys, "stdout", new_callable=io.StringIO),
              patch.object(demo.subprocess, "Popen", side_effect=StopIteration) as maven):
            with self.assertRaises(StopIteration):
                demo.main()
            self.assertIn("-Dtest=io.github.lunasaw.voglander.service.task.VisionMacDemoTest$InteractiveIT#interactive",
                          maven.call_args.args[0])
            env = maven.call_args.kwargs.get("env", os.environ).copy()
            self.assertEqual(env["CHAIN_DIR"], str(run))
            self.assertFalse(set(aliases).intersection(env))
            self.assertNotIn(PERSON, os.environ.keys())
            self.assertNotIn(EMPTY, os.environ.keys())
            return run, env, warnings.getvalue()

    def test_snapshot_pair_is_private_stable_and_child_only(self):
        before = {path.name: path.read_bytes() for path in self.device.iterdir()}
        run, env, warning = self.start()
        self.assertIn(PERSON, env.keys())
        self.assertIn(EMPTY, env.keys())
        self.assertNotIn("不提供模板试运行", warning)
        self.assertEqual(before, {path.name: path.read_bytes() for path in self.device.iterdir()})
        for source, key in ((self.person, PERSON), (self.empty, EMPTY)):
            saved = Path(env[key])
            self.assertTrue(saved.is_absolute())
            self.assertTrue(saved.resolve().is_relative_to(run.resolve()))
            self.assertFalse(saved.is_symlink())
            self.assertTrue(saved.is_file())
            self.assertEqual(saved.stat().st_mode & 0o777, 0o400)
            original = source.read_bytes()
            source.write_bytes(b"changed")
            self.assertEqual(saved.read_bytes(), original)

    def test_replacement_after_verification_cannot_change_copied_bytes(self):
        verify = demo.trial_sample

        def replace_input(directory, name, expected):
            data = verify(directory, name, expected)
            (self.device / name).write_bytes(b"replaced")
            return data

        with patch.object(demo, "trial_sample", side_effect=replace_input):
            _, env, _ = self.start()
        self.assertEqual(Path(env[PERSON]).read_bytes(), b"fixed person")
        self.assertEqual(Path(env[EMPTY]).read_bytes(), b"fixed empty")

    def expect_p0_only(self, **kwargs):
        run, env, warning = self.start(**kwargs)
        self.assertNotIn(PERSON, env.keys())
        self.assertNotIn(EMPTY, env.keys())
        self.assertIn("不提供模板试运行", warning)
        self.assertFalse(list(run.glob("*.jpg")))

    def test_missing_or_legacy_samples_do_not_fall_back_to_live_frames_or_env(self):
        (self.device / "present.jpg").write_bytes(self.person.read_bytes())
        (self.device / "absent.jpg").write_bytes(self.empty.read_bytes())
        self.empty.unlink()
        self.expect_p0_only()
        self.person.unlink()
        self.expect_p0_only()

    def test_wrong_digest_on_either_sample_disables_both(self):
        for source in (self.person, self.empty):
            with self.subTest(source=source.name):
                original = source.read_bytes()
                source.write_bytes(b"wrong")
                self.expect_p0_only()
                source.write_bytes(original)

    def test_links_and_non_regular_inputs_are_rejected(self):
        target = self.home / "outside.jpg"
        self.empty.rename(target)
        self.empty.symlink_to(target)
        self.expect_p0_only()
        self.empty.unlink()
        os.link(target, self.empty)
        self.expect_p0_only()
        self.empty.unlink()
        self.empty.mkdir()
        self.expect_p0_only()

    def test_invalid_sizes_are_rejected_even_with_matching_digest(self):
        for data in (b"", b"x" * (4 * 1024 * 1024 + 1)):
            with self.subTest(size=len(data)):
                self.person.write_bytes(data)
                self.expect_p0_only(person=data)

    def test_second_copy_failure_keeps_p0_and_discards_partial_pair(self):
        create = os.open
        copies = []

        def fail_second(path, flags, *args, **kwargs):
            if flags & os.O_CREAT and str(path).endswith(".jpg"):
                copies.append(path)
                if len(copies) == 2:
                    raise OSError("write failed")
            return create(path, flags, *args, **kwargs)

        with patch.object(os, "open", side_effect=fail_second):
            self.expect_p0_only()
        self.assertEqual(len(copies), 2)

    def test_absent_and_present_pins_match_the_desktop_catalog(self):
        self.assertEqual(demo.PRESENT, "c02019c4979c191eb739ddd944445ef408dad5679acab6fd520ef9d434bfbc63")
        self.assertEqual(demo.ABSENT, "f81cc44945b6cd0edadd97be6fb3fa8535a2a6cb5b6b04be42494d117b436257")


if __name__ == "__main__":
    unittest.main()
