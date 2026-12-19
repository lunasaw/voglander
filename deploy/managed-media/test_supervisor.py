"""Exercise the generation boundary without opening network listeners."""
from concurrent.futures import ThreadPoolExecutor
import secrets
import threading
import time
import unittest
import uuid
from unittest.mock import Mock

from supervisor import Fence, RequestError
from owned_zlm import Unknown, rows


def token():
    return str(uuid.uuid4())


def request(op, leg=None, **extra):
    return dict(site='north', node='node-a', nonce=token(), issuedMs=time.time_ns() // 1_000_000,
                op=op, **(leg or {}), **extra)


class Commands(unittest.TestCase):
    def setUp(self):
        self.node = Mock()
        self.node.generation = secrets.token_hex(32)
        self.node.open.return_value = 30002
        self.node.absent.return_value = True
        self.fence = Fence(self.node, 'north', 'node-a', 'UPPER')
        self.leg = dict(generation=self.node.generation, attempt=token(), owner=token(),
                        app='rtp', role='UPPER', stream='gb_managed_' + uuid.uuid4().hex)

    def send(self, op, **changes):
        return self.fence.handle(request(op, {**self.leg, **changes}))['status']

    def test_foreign_and_stale_not_admitted(self):
        for bad in [dict(owner=''), dict(generation=secrets.token_hex(32)), dict(role='LOWER'),
                    dict(stream='unmanaged'), dict(attempt=''), dict(app='other'), dict(unknown=1)]:
            with self.subTest(bad=bad), self.assertRaises(RequestError):
                self.send('open', **bad)
        for field, value in (('issuedMs', 0), ('site', 'elsewhere'), ('node', 'node-b')):
            with self.assertRaises(RequestError):
                self.fence.handle({**request('open', self.leg), field: value})
        self.node.open.assert_not_called()

    def test_nonce_and_immutable_binding(self):
        query = request('identity')
        self.assertEqual(self.fence.handle(query)['nonce'], query['nonce'])
        with self.assertRaises(RequestError):
            self.fence.handle(query)
        self.assertEqual(self.send('open'), 'PRESENT')
        self.assertEqual(self.send('proof'), 'PRESENT')
        for op, changes in [('open', {}), ('open', dict(attempt=token())),
                            ('stop', dict(owner=token())), ('proof', dict(attempt=token()))]:
            with self.subTest(op=op), self.assertRaises(RequestError):
                self.send(op, **changes)
        self.node.open.assert_called_once()
        self.node.stop.assert_not_called()

    def test_stop_before_late_open_never_allows_start(self):
        with self.assertRaises(RequestError):
            self.send('stop')
        with self.assertRaises(RequestError):
            self.send('open')
        self.node.open.assert_not_called()

    def test_no_stop_no_terminal_even_when_listener_disappears(self):
        self.send('open')
        self.node.present.return_value = False
        self.assertEqual(self.send('proof'), 'UNKNOWN')
        self.node.absent.assert_not_called()

    def test_conflicting_and_malformed_camera_request(self):
        lower = Fence(self.node, 'north', 'node-a', 'LOWER')
        leg = {**self.leg, 'role': 'LOWER', 'app': 'managed', 'stream': uuid.uuid4().hex}
        source = dict(address='127.0.0.1', port=28000, ssrc='0123456789', uri='rtsp://127.0.0.1/source',
                      username='', password='', **{'from': '', 'to': ''})
        for bad in [dict(uri='http://127.0.0.1/'), dict(uri='rtsp://x@127.0.0.1/src'),
                    dict(uri='rtsp://169.254.1.1/src'), dict(port=True), dict(port=80),
                    dict(ssrc='not-a-number'), dict(address='224.0.0.1'), dict(to='bad')]:
            with self.subTest(bad=bad), self.assertRaises(RequestError):
                lower.handle(request('start', leg, **{**source, **bad}))
        self.node.start.assert_not_called()

    def test_failed_stop_invalidates_positive_readiness(self):
        self.send('open')
        self.node.stop.side_effect = TimeoutError
        with self.assertRaises(TimeoutError):
            self.send('stop')
        self.assertEqual(self.send('proof'), 'UNKNOWN')

    def test_unknown_never_becomes_absence(self):
        self.node.open.side_effect = TimeoutError
        with self.assertRaises(TimeoutError):
            self.send('open')
        self.assertEqual(self.send('stop'), 'UNKNOWN')
        self.assertEqual(self.send('proof'), 'UNKNOWN')
        with self.assertRaises(RequestError):
            self.send('open')

    def test_repeated_absence_needs_new_observations(self):
        self.send('open')
        self.node.absent.side_effect = [False, True, TimeoutError, True]
        self.assertEqual(self.send('stop'), 'PRESENT')
        self.assertEqual(self.send('proof'), 'TERMINAL_ABSENT')
        with self.assertRaises(TimeoutError):
            self.send('proof')
        self.assertEqual(self.send('proof'), 'TERMINAL_ABSENT')
        self.assertEqual(self.node.absent.call_count, 4)
        with self.assertRaises(RequestError):
            self.send('open')

    def test_serializes_start_and_stop(self):
        started = threading.Event()
        allowed = threading.Event()

        def wait(*_):
            started.set()
            if not allowed.wait(3):
                raise TimeoutError
            return 32000

        self.node.open.side_effect = wait
        with ThreadPoolExecutor(2) as pool:
            first = pool.submit(self.send, 'open')
            self.assertTrue(started.wait(2))
            stopping = pool.submit(self.send, 'stop')
            self.assertFalse(stopping.done())
            allowed.set()
            self.assertEqual(first.result(3), 'PRESENT')
            self.assertEqual(stopping.result(3), 'TERMINAL_ABSENT')
            with self.assertRaises(RequestError):
                self.send('open')

    def test_never_accept_malformed_listing(self):
        self.assertEqual(rows({'code': 0}), [])
        for reply in [{}, {'code': False}, {'code': -1}, {'code': 0, 'data': None},
                      {'code': 0, 'data': {}}, {'code': 0, 'data': [], 'error': 'failed'}]:
            with self.subTest(reply=reply), self.assertRaises(Unknown):
                rows(reply)


if __name__ == '__main__':
    unittest.main()
