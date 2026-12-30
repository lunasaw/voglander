"""Offline checks for the SDK and the replay gates used by backend CI."""
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest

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

    def test_ci_resolves_dependencies_without_a_source_checkout(self):
        self.assertFalse(Path('scripts/backend-regression/prepare_sip.py').exists())
        for name in ('backend-regression', 'maven-build'):
            body = Path(f'.github/workflows/{name}.yml').read_text()
            self.assertNotIn('prepare_sip', body)
            self.assertNotIn('gb28181-proxy.git', body)
            self.assertIn('-Dmaven.repo.local=$RUNNER_TEMP/voglander-maven', body)

    def test_coverage_launcher_propagates_maven_and_report_failures(self):
        launcher = self.root / 'generate-coverage-report.sh'
        launcher.write_bytes(Path('generate-coverage-report.sh').read_bytes())
        scripts = self.root / 'scripts/backend-regression'
        scripts.mkdir(parents=True)
        (scripts / 'coverage.py').write_text("import os\nprint('coverage')\nexit(int(os.environ['REPORT_EXIT']))\n")
        mvn = self.root / 'mvn'
        mvn.write_text('#!/bin/bash\nset -eu\necho "$MAVEN_OPTS"\necho "$@"\nexit "$MAVEN_EXIT"\n')
        mvn.chmod(0o700)
        report = self.root / 'voglander-coverage-report/target/site/jacoco-aggregate/index.html'
        report.parent.mkdir(parents=True)
        report.write_text('report')
        env = dict(os.environ, GITHUB_ACTIONS='true', RUNNER_TEMP=str(self.root), MAVEN_OPTS='-Xmx1g',
                   PATH=str(self.root) + os.pathsep + os.environ['PATH'])
        for stage in ('MAVEN_EXIT', 'REPORT_EXIT', None):
            with self.subTest(stage=stage):
                result = subprocess.run(['bash', launcher, '-Ponvif-lab'], text=True, capture_output=True,
                                        env=env | {k: '9' if k == stage else '0'
                                                   for k in ('MAVEN_EXIT', 'REPORT_EXIT')})
                self.assertEqual(result.returncode, 9 if stage else 0, result.stderr)
                lines = result.stdout.splitlines()
                self.assertEqual(lines[0], '-Xmx1g')
                self.assertIn('-P!ossrh,backend-regression', lines[1])
                self.assertTrue(lines[1].endswith('-Ponvif-lab clean verify'))
                self.assertEqual('coverage' in lines, stage != 'MAVEN_EXIT')
