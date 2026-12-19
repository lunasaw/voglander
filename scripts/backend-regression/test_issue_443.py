"""Exercise the two mounted ZLM snapshot commands offline, without starting a media node."""
import configparser
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest

DEPLOY = Path(__file__).resolve().parents[2] / 'deploy'
TEMPLATES = ('single-site', 'acceptance-onebox')
ENTRY = '/product/zlm-entrypoint.sh'
FFMPEG = '/usr/bin/ffmpeg'


class SnapshotCommandTest(unittest.TestCase):
    def command(self, template):
        directory = DEPLOY / template
        config = configparser.ConfigParser(interpolation=None)
        config.read(directory / 'zlm.ini')
        self.assertEqual('0', config['protocol']['enable_hls'])
        self.assertEqual(FFMPEG, config['ffmpeg']['bin'])
        self.assertEqual(['/bin/sh', ENTRY, '--snapshot', '%s', '%s', '%s'],
                         shlex.split(config['ffmpeg']['snap']))
        return directory / 'zlm-entrypoint.sh'

    def test_input_scheme_selects_transport_and_preserves_arguments(self):
        with tempfile.TemporaryDirectory() as tmp:
            # Substitute only the fixed executable path in a private copy. Never run host FFmpeg.
            recorder = Path(tmp) / 'ffmpeg'
            recorder.write_text("#!/bin/sh\nprintf '%s\\0' \"$@\"\nexit 17\n")
            recorder.chmod(0o700)
            for template in TEMPLATES:
                entry = self.command(template)
                script = Path(tmp) / 'snapshot.sh'
                script.write_text(entry.read_text().replace(FFMPEG, str(recorder)))
                for source, tcp in (('rtsp://camera/test.m3u8', True), ('rtsps://camera/live.flv', True),
                                    ('http://camera/live.flv', False), ('https://camera/hls.m3u8', False),
                                    ('HtTp://camera/live', False), ('HTTPS://camera/live', False),
                                    ('rtmp://camera/old', True)):
                    with self.subTest(template=template, source=source):
                        url = source + '?next=rtsp://other&name=one two;$HOME*'
                        output = 'one frame [1].jpg'
                        result = subprocess.run(['/bin/sh', script, '--snapshot', recorder, url, output],
                                                cwd=tmp, env={}, capture_output=True, timeout=5)
                        self.assertEqual(17, result.returncode)
                        self.assertEqual(b'', result.stderr)
                        transport = ['-rtsp_transport', 'tcp'] if tcp else []
                        self.assertEqual(['-nostdin', '-loglevel', 'error', *transport,
                                          '-analyzeduration', '300000', '-probesize', '16384', '-i', url,
                                          '-y', '-f', 'mjpeg', '-frames:v', '1', '-threads', '1', '-an', output, ''],
                                         result.stdout.decode().split('\0'))

    def test_invalid_snapshot_arguments_fail_before_execution(self):
        for template in TEMPLATES:
            entry = self.command(template)
            for args in ([], [FFMPEG, 'input'], ['/bin/true', 'input', 'out'],
                         [FFMPEG, '', 'out'], [FFMPEG, 'input', ''], [FFMPEG, 'input', 'out', 'extra']):
                with self.subTest(template=template, args=args):
                    result = subprocess.run(['/bin/sh', entry, '--snapshot', *args],
                                            env={}, capture_output=True, timeout=5)
                    self.assertEqual(2, result.returncode)
                    self.assertEqual(b'', result.stdout)
                    self.assertNotIn(b'input', result.stderr)

    def test_startup_keeps_environment_validation(self):
        for template in TEMPLATES:
            with self.subTest(template=template):
                entry = DEPLOY / template / 'zlm-entrypoint.sh'
                subprocess.run(['/bin/sh', '-n', entry], check=True, timeout=5)
                result = subprocess.run(['/bin/sh', entry], env={'VOG_ZLM_SECRET': ''},
                                        capture_output=True, timeout=5)
                self.assertEqual(2, result.returncode)
                self.assertIn(b'Invalid media secret', result.stderr)


if __name__ == '__main__':
    unittest.main()
