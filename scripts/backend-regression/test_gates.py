import copy
import csv
import hashlib
import json
import os
import time
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

import summary
from inventory import mappings, reviewed_counts
from summary import summarize


class Gates(unittest.TestCase):
    def test_incomplete_startup_is_not_an_inventory(self):
        log = "3 mappings in 'requestMappingHandlerMapping'\n\t{GET [/a || /b]}: handler"
        self.assertIsNone(mappings(log))
        log += '\n\t{ [/error]}: framework\n\t{ [/disabled/**]}: fallback'
        self.assertEqual(mappings(log), {'GET /a', 'GET /b', 'ANY /disabled/**'})

    def test_incomplete_or_mixed_runs_fail(self):
        main = dict(selected=summary.ACTIVE_SUITES, passed=True, commit='commit', jarSHA256='sha',
                    totals=dict(groupCount=12, requests=221, assertions=692, failures=0, failedSteps=0),
                    results={'onvif-repro': dict(passed=True, requests=15, assertions=46)})
        def extension(groups, requests, assertions):
            return dict(source='commit', artifact='sha', groups=list(range(groups)), requests=requests,
                        assertions=assertions, failedAssertions=0, failedSteps=[], providerLedgerExact=True)
        batches = dict(main=main, map=extension(4, 79, 211), edge=extension(2, 25, 78))
        with TemporaryDirectory() as tmp:
            def run(data):
                for name, batch in data.items():
                    path = Path(tmp) / name
                    path.mkdir(exist_ok=True)
                    (path / 'summary.json').write_text(json.dumps(batch))
                return summarize(Path(tmp), 'commit', 'sha')
            self.assertEqual(run(batches)['assertions'], 981)
            for name, key, value in [('main', 'selected', ['business']), ('main', 'passed', False),
                                      ('map', 'requests', 78), ('edge', 'artifact', 'stale'),
                                      ('edge', 'failedSteps', [1]), ('map', 'source', 'stale')]:
                with self.subTest(name=name, key=key):
                    invalid = copy.deepcopy(batches)
                    invalid[name][key] = value
                    self.assertRaises(ValueError, run, invalid)


class DeviceExportEvidence(unittest.TestCase):
    """Only synthetic runner metadata. No application, HTTP or replay is started."""

    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name)
        registered, inputs = summary.reviewed_inventory()
        self.expected_total = reviewed_counts(registered)['distinct']
        self.runtime = set(registered['routes'])
        self.probes = inputs['routes']
        exports = {key for key in self.runtime if '/device-exports' in key}
        self.assertEqual((len(self.runtime), len(self.probes), len(exports)), (self.expected_total, 33, 2))
        self.extras = sorted(self.runtime - self.probes.keys() - exports)
        self.save('routes.json', dict(distinct=len(self.runtime)))
        self.save('main/work/cloud/evidence/summary.json', dict(verifiedOptionalRoutes=self.extras[:2]))
        for name, key in zip(('map', 'edge'), self.extras[-2:]):
            self.save(name + '/summary.json', dict(routes={key: dict(steps=[1], failedSteps=[])}))
        self.web = self.out / 'voglander-web'
        self.jar = self.web / 'target/voglander.jar'
        self.xml = self.jar.parent / 'surefire-reports' / f'TEST-{summary.EXPORT_CLASS}.xml'
        self.xml.parent.mkdir(parents=True)
        self.suite = ET.Element('testsuite', name=summary.EXPORT_CLASS, tests='32', errors='0', failures='0', skipped='0')
        ET.SubElement(ET.SubElement(self.suite, 'properties'), 'property', name='basedir', value=str(self.web))
        for case in sorted(summary.EXPORT_CASES):
            ET.SubElement(self.suite, 'testcase', name=case, classname=summary.EXPORT_CLASS)
        self.jar.write_bytes(b'test artifact')
        self.sha = hashlib.sha256(self.jar.read_bytes()).hexdigest()
        self.commit = 'a' * 40
        self.stamp = time.time_ns() - 1_000_000_000
        self.start = self.stamp - 10_000_000_000

    def save(self, name, value):
        path = self.out / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(value))

    def verify(self, suite=None, offset=0, commit=None, digest=None):
        if suite is not None:
            self.xml.write_bytes(ET.tostring(suite))
            stamp = self.stamp + offset
            os.utime(self.xml, ns=(stamp, stamp))
        with patch.object(summary, 'WEB', self.web), patch.dict(os.environ, GOV_STARTED_NS=str(self.start)), \
                patch('summary.subprocess.check_output', return_value=self.commit):
            _, snapshot = summary.snapshot_exports(self.commit, self.sha, self.stamp)
            return summary.verify_routes(self.out, self.runtime, self.probes, commit or self.commit,
                                         digest or self.sha, snapshot)

    def test_disjoint_route_sets(self):
        total, evidence = self.verify(self.suite)
        self.assertEqual((total, len(evidence['routes']), evidence['tests']), (self.expected_total, 2, 32))
        self.assertEqual(evidence['sha256'], hashlib.sha256(self.xml.read_bytes()).hexdigest())

    def test_reproducible_jar_time_is_independent_of_report_time(self):
        fixed = 318211200_000_000_000  # 1980-02-01 00:00:00 UTC
        os.utime(self.jar, ns=(fixed, fixed))
        total, evidence = self.verify(self.suite)
        self.assertEqual((total, evidence['tests']), (self.expected_total, 32))
        self.assertEqual(set(evidence), {'routes', 'sha256', 'tests'})

    def test_frozen_report_and_build_must_survive_replay(self):
        self.verify(self.suite)
        with patch.object(summary, 'WEB', self.web), patch.dict(os.environ, GOV_STARTED_NS=str(self.start)), \
                patch('summary.subprocess.check_output', return_value=self.commit):
            _, snapshot = summary.snapshot_exports(self.commit, self.sha, self.stamp)
            verify = summary.verify_exports
            self.assertEqual(verify(self.commit, self.sha, snapshot)['tests'], 32)
            for invalid in ('', snapshot + '0', snapshot.replace(str(self.stamp), str(self.stamp + 1))):
                self.assertRaises(ValueError, verify, self.commit, self.sha, invalid)
            with patch.dict(os.environ, GOV_STARTED_NS=str(self.start + 1)):
                self.assertRaises(ValueError, verify, self.commit, self.sha, snapshot)
            self.jar.write_bytes(b'other artifact')
            self.assertRaises(ValueError, verify, self.commit, self.sha, snapshot)
            self.assertRaises(ValueError, verify, self.commit, hashlib.sha256(self.jar.read_bytes()).hexdigest(), snapshot)
            self.jar.write_bytes(b'test artifact')
            for stamp in (self.stamp - 1_000_000_000, self.stamp + 500_000_000):
                os.utime(self.xml, ns=(stamp, stamp))
                self.assertRaises(ValueError, verify, self.commit, self.sha, snapshot)
            self.xml.write_bytes(self.xml.read_bytes() + b'\n')
            os.utime(self.xml, ns=(self.stamp, self.stamp))
            self.assertRaises(ValueError, verify, self.commit, self.sha, snapshot)

    def test_mixed_missing_or_duplicate_routes(self):
        self.save('routes.json', dict(distinct=436))
        self.assertRaises(ValueError, self.verify, self.suite)
        self.save('routes.json', dict(distinct=len(self.runtime)))
        self.save('main/work/cloud/evidence/summary.json', dict(verifiedOptionalRoutes=[]))
        self.assertRaises(ValueError, self.verify, self.suite)
        self.save('main/work/cloud/evidence/summary.json', dict(verifiedOptionalRoutes=self.extras[:2]))
        with patch.dict(self.probes, {'GET /replacement': 200}):
            self.assertRaises(ValueError, self.verify, self.suite)

    def test_both_profiles_register_zlm_and_monitoring_and_reject_route_substitution(self):
        registered, expected = summary.reviewed_inventory()
        for key in ('GET /api/v1/monitoring/dashboard', 'GET /api/v1/monitoring/metrics/{metricKey}/snapshots'):
            self.assertEqual(expected['routes'][key], 200)
            self.assertCountEqual(registered['routes'][key], ['backend', 'default-backend'])
        for method in ('GET', 'PUT'):
            key = method + ' /business-settings/embedded-zlm'
            self.assertCountEqual(registered['routes'][key], ['backend', 'default-backend'])
            with self.subTest(method=method):
                original = self.runtime
                self.runtime = (original - {key}) | {method + ' /replacement'}
                try:
                    self.assertRaises(ValueError, self.verify, self.suite)
                finally:
                    self.runtime = original

    def test_extension_and_probe_routes_cannot_be_substituted(self):
        probe = next(iter(self.probes))
        with patch.dict(self.probes):
            self.probes['GET /replacement'] = self.probes.pop(probe)
            self.assertRaises(ValueError, self.verify, self.suite)
        export_route = next(iter(summary.EXPORT_ROUTES))
        for key in (probe, 'GET /replacement', export_route):
            self.save('edge/summary.json', dict(routes={key: dict(steps=[1], failedSteps=[])}))
            with self.subTest(route=key):
                self.assertRaises(ValueError, self.verify, self.suite)
        self.save('edge/summary.json', dict(routes={self.extras[-1]: dict(steps=[1], failedSteps=[1])}))
        self.assertRaises(ValueError, self.verify, self.suite)

    def test_missing_stale_or_mixed_artifacts(self):
        self.assertRaises(ValueError, self.verify)
        for args in (dict(offset=-20_000_000_000), dict(offset=2_000_000_000),
                     dict(commit='b' * 40), dict(digest='f' * 64)):
            with self.subTest(**args):
                self.assertRaises(ValueError, self.verify, self.suite, **args)

    def test_local_build_window_requires_fresh_class_and_checkout(self):
        self.verify(self.suite)
        compiled = self.jar.parent / 'test-classes' / (summary.EXPORT_CLASS.replace('.', '/') + '.class')
        compiled.parent.mkdir(parents=True)
        reflog = self.out / 'checkout'
        for file in (compiled, reflog):
            file.touch()
            os.utime(file, ns=(self.start, self.start))
        with patch.object(summary, 'WEB', self.web), patch.dict(os.environ, clear=True), \
                patch('summary.subprocess.check_output', side_effect=[self.commit, str(reflog)] * 3 + [self.commit]):
            self.assertEqual(summary.snapshot_exports(self.commit, self.sha, self.stamp)[0]['tests'], 32)
            for file in (compiled, reflog):
                later = self.stamp + 2_000_000_000
                os.utime(file, ns=(later, later))
                self.assertRaises(ValueError, summary.snapshot_exports, self.commit, self.sha, self.stamp)
                os.utime(file, ns=(self.start, self.start))
            os.environ['GITHUB_ACTIONS'] = 'true'
            self.assertRaises(ValueError, summary.snapshot_exports, self.commit, self.sha, self.stamp)

    def test_xml_requires_each_instance_once_and_successful(self):
        for tag in ('error', 'failure', 'skipped', 'flakyFailure', 'rerunError'):
            bad = copy.deepcopy(self.suite)
            ET.SubElement(bad.find('testcase'), tag)
            with self.subTest(tag=tag):
                self.assertRaises(ValueError, self.verify, bad)
        for key in ('errors', 'failures', 'skipped', 'tests', 'name'):
            with self.subTest(key=key), patch.dict(self.suite.attrib, {key: '1'}):
                self.assertRaises(ValueError, self.verify, self.suite)
        cases = self.suite.findall('testcase')
        param = next(c for c in cases if c.get('name').endswith('[18]'))
        for attrs in (dict(name=cases[0].get('name')), dict(name='other[18]'), dict(classname='other')):
            with self.subTest(attrs=attrs), patch.dict(param.attrib, attrs):
                self.assertRaises(ValueError, self.verify, self.suite)
        self.suite.remove(param)
        self.assertRaises(ValueError, self.verify, self.suite)


if __name__ == '__main__':
    unittest.main()
