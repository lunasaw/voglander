import tempfile
import unittest
from pathlib import Path

from task_fixture import FixtureIndex, archive_frames, utc
from vision import ffmpeg

class FixtureIndexTest(unittest.TestCase):
    def test_archive_coverage_survives_restart_and_excludes_running_sources(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'fixture.db'
            db = FixtureIndex(path)
            db.record('north', 'a' * 32 + '.mp4', 100, 120)
            db.record('west', 'b' * 32 + '.mp4', 120, 140)
            reopened = FixtureIndex(path)
            self.assertEqual([('north', 'a' * 32 + '.mp4')],
                             [(x['camera'], x['id']) for x in reopened.archive(110, 120)])
            with self.assertRaises(ValueError):
                reopened.record('../camera', 'https://example.com/video', 130, 140)

    def test_archive_decodes_original_window_with_replay_offset(self):
        import subprocess
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'clip.mp4'
            subprocess.run(ffmpeg('-f', 'lavfi', '-i', 'color=red:s=640x360:r=6:d=4',
                                  '-c:v', 'libx264', '-movflags', '+faststart', path), check=True, capture_output=True)
            frames = list(archive_frames(path.read_bytes(), 100, 102, 103.1))
            self.assertEqual([2000, 3000], [offset for offset, jpeg in frames])
            self.assertTrue(all(jpeg.startswith(b'\xff\xd8') for _, jpeg in frames))
            self.assertEqual('1970-01-01T00:01:42+00:00', utc(102))

if __name__ == '__main__':
    unittest.main()

class FixtureProtocolTest(unittest.TestCase):
    def test_internal_task_endpoints_require_the_fixture_token(self):
        from http.server import ThreadingHTTPServer
        import json
        from threading import Thread
        from types import SimpleNamespace
        from urllib.request import urlopen, Request
        from urllib.error import HTTPError
        from search_ops import api

        adapter = SimpleNamespace(units=lambda window: [{'camera': 'north', 'unitId': 'source-a'}],
                                  online_stream=lambda unit: None)
        app = SimpleNamespace(face_route=None, task_fixture=adapter, token='test-secret')
        with ThreadingHTTPServer(('127.0.0.1', 0), api(app)) as server:
            runner = Thread(target=server.serve_forever, daemon=True)
            runner.start()
            url = f'http://127.0.0.1:{server.server_port}/task-fixture/plan'
            try:
                with self.assertRaises(HTTPError) as denied:
                    urlopen(Request(url, method='POST', data=b'{}'))
                self.assertEqual(403, denied.exception.code)
                with urlopen(Request(url, method='POST', data=b'{}', headers={'X-Vision-Token':'test-secret'})) as response:
                    self.assertEqual({'units': [{'camera': 'north', 'unitId': 'source-a'}]}, json.load(response))
                with self.assertRaises(HTTPError) as forbidden_stream:
                    urlopen(Request(url.rsplit('/',1)[0]+'/preview', method='POST',
                                    data=json.dumps({'unitId':'anything','sdp':'v=0\r\n'}).encode(),
                                    headers={'X-Vision-Token':'test-secret'}))
                self.assertEqual(422, forbidden_stream.exception.code)
            finally:
                server.shutdown()
                runner.join()
