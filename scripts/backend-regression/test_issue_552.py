"""Exercise the online single-site Maven step with offline SDK and Maven doubles."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class SingleSiteSip(unittest.TestCase):
    def test_prepare_before_package_and_stop_on_sdk_failure(self):
        image = Path('deploy/single-site/Dockerfile').read_text().replace('\\\n', ' ')
        build, sealed = image.split('FROM scratch AS vog_maven_snapshot')
        self.assertIn('--network=none', sealed)
        self.assertNotIn('prepare_sip', sealed)
        step, = (line for line in build.splitlines() if line.startswith('RUN ') and 'mvn ' in line)
        mounts, command = step.split('set -eu;', 1)
        self.assertIn('target=/root/.m2/repository', mounts)
        self.assertIn('type=tmpfs,target=/tmp/sip-sdk', mounts)
        self.assertIn('type=secret,id=vog_maven_settings', mounts)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            scripts = root / 'scripts/backend-regression'
            scripts.mkdir(parents=True)
            (scripts / 'prepare_sip.py').write_text(
                'import os\n'
                'def install(source, local):\n'
                '    print("sdk", source, local, os.getenv("MAVEN_ARGS", ""))\n'
                '    raise SystemExit(int(os.environ["SDK_EXIT"]))\n')
            mvn = root / 'mvn'
            mvn.write_text('#!/bin/sh\necho "mvn $MAVEN_ARGS $*"\n')
            mvn.chmod(0o700)
            settings = root / 'settings.xml'
            command = 'set -eu; ' + command.replace('/run/secrets/vog_maven_settings', str(settings))
            for code, custom in [(7, False), (0, False), (0, True)]:
                with self.subTest(code=code, custom=custom):
                    if custom:
                        settings.touch()
                    result = subprocess.run(['sh', '-c', command], cwd=root, text=True, capture_output=True,
                                            env={'PATH': tmp + os.pathsep + os.environ['PATH'], 'SDK_EXIT': str(code)})
                    self.assertEqual(result.returncode, code, result.stderr)
                    lines = result.stdout.splitlines()
                    self.assertEqual(len(lines), 1 if code else 2)
                    self.assertTrue(lines[0].startswith('sdk /tmp/sip-sdk /root/.m2/repository'))
                    for line in lines:
                        self.assertEqual(f'-s {settings}' in line, custom)
                    if not code:
                        self.assertIn('-Dmaven.repo.local=/root/.m2/repository', lines[1])
                        self.assertTrue(lines[1].endswith('-pl voglander-web -am package'))
