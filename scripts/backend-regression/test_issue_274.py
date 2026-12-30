"""Offline checks for the SDK and the replay gates used by backend CI."""
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import prepare_sip
import test_gates


class RegressionRoutes(unittest.TestCase):
    def test_reviewed_http_inventory(self):
        for method in ('test_disjoint_route_sets',
                       'test_both_profiles_register_zlm_and_monitoring_and_reject_route_substitution',
                       'test_mixed_missing_or_duplicate_routes',
                       'test_extension_and_probe_routes_cannot_be_substituted'):
            with self.subTest(method=method):
                result = test_gates.DeviceExportEvidence(method).run()
                self.assertEqual(result.testsRun, 1)
                self.assertFalse(result.skipped or result.expectedFailures)
                self.assertTrue(result.wasSuccessful(), result.errors + result.failures)


class SipSdk(unittest.TestCase):
    def setUp(self):
        work = TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.local = self.root / 'cache'
        self.pom = self.root / 'pom.xml'
        self.pom.write_text('<project><version>1.8.14</version></project>')

    def test_release_does_not_prepare_sources(self):
        with patch('prepare_sip.subprocess.run') as run:
            prepare_sip.prepare_ci(self.local, self.root, '1.8.15')
            run.assert_not_called()

    def test_pinned_build_and_isolated_repository(self):
        self.assertRegex(prepare_sip.REVISION, r'^[0-9a-f]{40}$')
        with patch('prepare_sip.subprocess.run') as run, \
                patch('prepare_sip.subprocess.check_output', return_value=prepare_sip.REVISION + '\n'):
            prepare_sip.install(self.root, self.local)
        fetch = run.call_args_list[1].args[0]
        self.assertEqual(fetch[-2:], ('https://github.com/lunasaw/gb28181-proxy.git', prepare_sip.REVISION))
        self.assertTrue(all(c.kwargs == {'cwd': self.root, 'check': True} for c in run.call_args_list))
        args = run.call_args.args[0]
        self.assertEqual((args[0], args[-1]), ('mvn', 'install'))
        self.assertIn('-Dmaven.repo.local=' + str(self.local), args)
        modules = args[args.index('-pl') + 1].split(',')
        self.assertIn('sip-gb28181/gb28181-client', modules)
        self.assertIn('sip-gb28181/gb28181-server', modules)
        self.assertIn('sip-gateway/sip-gateway-spring-boot-starter', modules)
        self.assertIn('sip-gateway/sip-gateway-bom', modules)
        self.assertIn('-am', args)

    def test_rejects_unexpected_revision_or_incompatible_version(self):
        for revision, reason in [('0' * 40, 'revision'), (prepare_sip.REVISION, 'versions')]:
            with self.subTest(reason=reason), patch('prepare_sip.subprocess.run') as run, \
                    patch('prepare_sip.subprocess.check_output', return_value=revision):
                if reason == 'versions':
                    self.pom.write_text('<project><version>0.0.0</version></project>')
                with self.assertRaisesRegex(ValueError, reason):
                    prepare_sip.install(self.root, self.local)
                self.assertNotIn('mvn', [c.args[0][0] for c in run.call_args_list])

    def test_coverage_launcher_keeps_failures_and_uses_the_pinned_sdk(self):
        launcher = self.root / 'generate-coverage-report.sh'
        launcher.write_bytes(Path('generate-coverage-report.sh').read_bytes())
        scripts = self.root / 'scripts/backend-regression'
        scripts.mkdir(parents=True)
        (scripts / 'prepare_sip.py').write_text("import os\nprint('sdk')\nexit(int(os.environ['SDK_EXIT']))\n")
        (scripts / 'coverage.py').write_text("import os\nprint('coverage')\nexit(int(os.environ['REPORT_EXIT']))\n")
        mvn = self.root / 'mvn'
        mvn.write_text('#!/bin/bash\nset -eu\necho "$MAVEN_OPTS"\necho "$@"\nexit "$MAVEN_EXIT"\n')
        mvn.chmod(0o700)
        report = self.root / 'voglander-coverage-report/target/site/jacoco-aggregate/index.html'
        report.parent.mkdir(parents=True)
        report.write_text('report')
        env = dict(os.environ, GITHUB_ACTIONS='true', RUNNER_TEMP=str(self.root), MAVEN_OPTS='-Xmx1g',
                   PATH=str(self.root) + os.pathsep + os.environ['PATH'])
        for stage in ('SDK_EXIT', 'MAVEN_EXIT', 'REPORT_EXIT', None):
            with self.subTest(stage=stage):
                result = subprocess.run(['bash', launcher, '-Ponvif-lab'], text=True, capture_output=True,
                                        env=env | {k: '9' if k == stage else '0'
                                                   for k in ('SDK_EXIT', 'MAVEN_EXIT', 'REPORT_EXIT')})
                self.assertEqual(result.returncode, 9 if stage else 0, result.stderr)
                lines = result.stdout.splitlines()
                self.assertEqual(lines[0], 'sdk')
                if stage == 'SDK_EXIT':
                    self.assertEqual(lines, ['sdk'])
                    continue
                self.assertEqual(lines[1], '-Xmx1g -Dmaven.repo.local=' + str(self.root / 'voglander-maven'))
                self.assertIn('-P!ossrh,backend-regression', lines[2])
                self.assertTrue(lines[2].endswith('-Ponvif-lab clean verify'))
                self.assertEqual('coverage' in lines, stage != 'MAVEN_EXIT')
