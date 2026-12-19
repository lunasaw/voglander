"""Run with the same Linux/GStreamer libraries as archive-worker.py, without a camera."""
from contextlib import contextmanager
import time
import unittest
from unittest.mock import patch

import profile_g_rtsp as rtsp


class RecordingConnection(rtsp.Connection):
    """Drive the real exchange loop with deterministic transport and cancellation points."""
    fd = 1

    def __init__(self, *replies, cancel=None):
        self.seq = self.challenges = 0
        self.stopping = cancel == "before"
        self.cancel = cancel
        self.sent = []
        self.replies = iter(replies)

    def request(self, verb, *_):
        self.sent.append(verb)
        self.seq += 1

    def select(self, *_):
        if self.cancel in ("waiting", "ready"):
            self.stopping = True
        return ([] if self.cancel == "waiting" else [self.fd]), [], []

    @contextmanager
    def read(self, _):
        if self.stopping:
            raise AssertionError("read started after cancellation")
        code = next(self.replies)
        if self.cancel == "receiving":
            self.stopping = True
        yield object(), code

    def authenticate(self, _):
        self.challenges += 1
        if self.cancel == "auth":
            self.stopping = True
        if self.cancel == "failed-auth":
            raise ValueError()

    def run(self, verb):
        with patch.object(rtsp, "select", self), patch.object(rtsp, "field", lambda *_: str(self.seq)):
            with self.exchange(verb, "unused", {}, time.monotonic() + 1) as (_, status):
                return status


class ReplayExchangeTest(unittest.TestCase):
    def test_cancelled_exchange_cannot_send_again_or_acknowledge_a_late_reply(self):
        for verb in ("PLAY", "PAUSE"):
            for phase in ("before", "waiting", "ready", "receiving", "auth"):
                with self.subTest(verb=verb, cancel=phase):
                    connection = RecordingConnection(401 if phase == "auth" else 200, cancel=phase)
                    with self.assertRaises(OSError):
                        connection.run(verb)
                    self.assertEqual(connection.sent, [] if phase == "before" else [verb])
                    self.assertEqual(connection.challenges, int(phase == "auth"))

    def test_only_one_authenticated_retry_on_the_same_connection(self):
        for replies in ((200,), (455,), (401, 200), (401, 401)):
            with self.subTest(replies=replies):
                connection = RecordingConnection(*replies)
                self.assertEqual(connection.run("PLAY"), replies[-1])
                self.assertEqual(connection.sent, ["PLAY"] * len(replies))
                self.assertEqual(connection.challenges, len(replies) - 1)

    def test_failed_authentication_cannot_trigger_a_retry(self):
        connection = RecordingConnection(401, cancel="failed-auth")
        with self.assertRaises(ValueError):
            connection.run("PAUSE")
        self.assertEqual(connection.sent, ["PAUSE"])
        self.assertEqual(connection.challenges, 1)

    def test_teardown_runs_once_and_other_connection_remains_usable(self):
        first, peer = RecordingConnection(401, 401, cancel="waiting"), RecordingConnection(200)
        with self.assertRaises(OSError):
            first.run("PAUSE")
        # Replay.run clears the stop marker exclusively for the final TEARDOWN.
        first.cancel, first.stopping = None, False
        self.assertEqual(first.run("TEARDOWN"), 401)
        self.assertEqual(first.sent, ["PAUSE", "TEARDOWN"])
        self.assertEqual(peer.run("PLAY"), 200)
        self.assertEqual(peer.sent, ["PLAY"])


if __name__ == "__main__":
    unittest.main()
