"""Offline checks for direct SIP release consumption in the online and local builds."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class SingleSiteSip(unittest.TestCase):
    def test_package_directly_with_optional_settings_and_propagate_failure(self):
        image = Path('deploy/single-site/Dockerfile').read_text().replace('\\\n', ' ')
        build, sealed = image.split('FROM scratch AS vog_maven_snapshot')
        self.assertIn('--network=none', sealed)
        self.assertNotIn('prepare_sip', image)
        self.assertNotIn('sip-sdk', image)
        step, = (line for line in build.splitlines() if line.startswith('RUN ') and 'mvn ' in line)
        mounts, command = step.split('set -eu;', 1)
        self.assertIn('target=/root/.m2/repository', mounts)
        self.assertIn('type=secret,id=vog_maven_settings', mounts)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            mvn = root / 'mvn'
            mvn.write_text('#!/bin/sh\necho "mvn $*"\nexit "$MVN_EXIT"\n')
            mvn.chmod(0o700)
            settings = root / 'settings.xml'
            command = 'set -eu; ' + command.replace('/run/secrets/vog_maven_settings', str(settings))
            for code, custom in [(7, False), (0, False), (0, True)]:
                with self.subTest(code=code, custom=custom):
                    if custom:
                        settings.touch()
                    result = subprocess.run(['/bin/sh', '-c', command], cwd=root, text=True, capture_output=True,
                                            env={'PATH': tmp, 'MVN_EXIT': str(code)})
                    self.assertEqual(result.returncode, code, result.stderr)
                    line, = result.stdout.splitlines()
                    self.assertEqual(f'-s {settings}' in line, custom)
                    self.assertIn('-Dmaven.repo.local=/root/.m2/repository', line)
                    self.assertTrue(line.endswith('-pl voglander-web -am package'))

    def test_local_build_uses_only_published_sdk(self):
        build = Path('scripts/build-gb-local.sh').read_text()
        for source in ('/sip-proxy', 'sip_ref=', '/sip"', '-am install', '-Dgb28181-proxy.version='):
            self.assertNotIn(source, build)
        subprocess.run(['bash', '-n', 'scripts/build-gb-local.sh'], check=True)
        subprocess.run([sys.executable, '-B', '-m', 'unittest',
                        'test_gb_local.LocalPortTest.test_release_and_known_local_bundles_pass_before_restart',
                        'test_gb_local.LocalPortTest.test_missing_mixed_and_duplicate_sdk_jars_block_restart'],
                       cwd='scripts', check=True)
