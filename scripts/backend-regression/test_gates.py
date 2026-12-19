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
from inventory import mappings
from summary import summarize


class Gates(unittest.TestCase):
    def test_incomplete_startup_is_not_an_inventory(self):
        log = "3 mappings in 'requestMappingHandlerMapping'\n\t{GET [/a || /b]}: handler"
        self.assertIsNone(mappings(log))
        log += '\n\t{ [/error]}: framework\n\t{ [/disabled/**]}: fallback'
        self.assertEqual(mappings(log), {'GET /a', 'GET /b', 'ANY /disabled/**'})

    def test_incomplete_or_mixed_runs_fail(self):
        main = dict(allSuites=True, passed=True, commit='commit', jarSHA256='sha',
                    totals=dict(groupCount=163, requests=2139, assertions=6953, failures=0, failedSteps=0))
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
            self.assertEqual(run(batches)['assertions'], 7242)
            for name, key, value in [('main', 'allSuites', False), ('main', 'passed', False),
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
        self.runtime = set(json.loads((summary.HERE / 'runtime.json').read_bytes())['routes'])
        self.probes = json.loads((summary.WEB / 'src/test/resources/runtime-routes-v1.json').read_bytes())['routes']
        source = summary.HERE / 'runner/kits/coverage-1213/routes.csv'
        original = {' '.join(pair) for pair in list(csv.reader(source.read_text().splitlines()))[1:]}
        self.rows = [dict(method=key.split()[0], path=key.split()[1], best='response',
                          checks=[dict(level='response')]) for key in sorted(original)]
        exports = {key for key in self.runtime if '/device-exports' in key}
        self.rows.extend(dict(method=key.split()[0], path=key.split()[1], best='none', checks=[])
                         for key in sorted(exports))
        rest = self.runtime - original - self.probes.keys() - exports
        self.assertEqual((len(original), len(rest), len(exports)), (430, 12, 2))
        self.extras = sorted(rest)
        self.save('main/work/cloud/evidence/summary.json', dict(verifiedOptionalRoutes=self.extras[:-2]))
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
        self.save('main/work/core/coverage.json', self.rows)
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
        self.assertEqual((total, len(evidence['routes']), evidence['tests']), (478, 2, 32))
        self.assertEqual(evidence['sha256'], hashlib.sha256(self.xml.read_bytes()).hexdigest())

    def test_reproducible_jar_time_is_independent_of_report_time(self):
        fixed = 318211200_000_000_000  # 1980-02-01 00:00:00 UTC
        os.utime(self.jar, ns=(fixed, fixed))
        total, evidence = self.verify(self.suite)
        self.assertEqual((total, evidence['tests']), (478, 32))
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
        for key, value in [('path', '/replacement'), ('path', self.rows[1]['path']), ('best', 'none'), ('checks', [])]:
            with self.subTest(key=key, value=value), patch.dict(self.rows[0], {key: value}):
                self.assertRaises(ValueError, self.verify, self.suite)
        with patch.dict(self.rows[-1], best='response', checks=[dict(level='response')]):
            self.assertRaises(ValueError, self.verify, self.suite)
        with patch.dict(self.probes, {'GET /replacement': 200}):
            self.assertRaises(ValueError, self.verify, self.suite)
        self.rows.append(self.rows[0])
        self.assertRaises(ValueError, self.verify, self.suite)
        del self.rows[-2:]
        self.assertRaises(ValueError, self.verify, self.suite)

    def test_extension_and_probe_routes_cannot_be_substituted(self):
        probe = next(iter(self.probes))
        with patch.dict(self.probes):
            self.probes['GET /replacement'] = self.probes.pop(probe)
            self.assertRaises(ValueError, self.verify, self.suite)
        for key in (probe, 'GET /replacement', self.rows[-1]['method'] + ' ' + self.rows[-1]['path']):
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
