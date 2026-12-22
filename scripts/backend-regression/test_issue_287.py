"""Offline #287 selection and evidence checks. No API samples or private inputs."""
from copy import deepcopy
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from xml.etree import ElementTree as ET
from unittest.mock import patch

STATE = Path(__file__).resolve().parent / 'state'
sys.path.insert(0, str(STATE))
from selection import plans, positions, select, targets, prepare
from checks import Observer
from build import revision, verify_candidate
from verify_apifox import sha
import verify_paired as paired
from replay import validate


def metadata():
    steps = [dict(name='7/' + n, scenario=7, position=i, requestId=20 + i, fingerprint=n * 64,
                  tests=2, observe=True) for i, n in enumerate('ab', 1)]
    entries = [dict(expectedRef=s['name'], observedRef=s['name'], ref=s['name'].split('/')[1],
                    scenario=s['scenario'], position=s['position'], requestId=s['requestId'],
                    fingerprint=s['fingerprint'], tests=2, status=204, ordered=True,
                    requestError=False, skipped=False, failed=[], assertions=2) for s in steps]
    report = dict(passed=True, expected=2, actual=2, requestCount=2, orderVerified=True, failures=0,
                  expectedAssertions=4, assertions=4, assertionsVerified=True, executions=entries)
    return steps, report, {s['name']: {'pass': True, 'check': 'observed'} for s in steps}


class StateEvidenceTests(unittest.TestCase):
    def test_reviewed_inventory(self):
        approved = {
            9147818, 9147858, 9147859, 9147861, 9147883, 9147885, 9147886, 9147888, 9147889, 9147890,
            9147897, 9147899, 9147900, 9147902, 9147903, 9147907, 9147908, 9147909, 9147917, 9147918,
            9147920, 9147921, 9147922, 9147923, 9147924, 9147925, 9147926, 9147927, 9147928, 9147929,
            9147930, 9147931, 9147957, 9147962, 9147963, 9147966, 9147967, 9147982, 9147983, 9147993,
            9148018, 9148020, 9148023, 9148025, 9148026, 9148029, 9148030, 9148031, 9148032, 9148033,
            9148041, 9148101,
        }
        self.assertEqual(approved, set(targets))
        self.assertEqual(approved, select(list(plans)))
        self.assertEqual(227, sum(map(len, targets.values())))
        for n, chosen in targets.items():
            self.assertTrue(chosen and len(chosen) == len(set(chosen)))
            if n in positions:
                self.assertTrue(set(chosen) <= positions[n])
        self.assertEqual({1, 4, 6, 7}, positions[9147888])
        self.assertEqual({1, 2, 3, 11, 13}, positions[9148101])
        self.assertEqual(set(range(1, 20)) - {12, 13}, positions[9148031])

    def test_suspended_and_ambiguous_selection(self):
        for names in ([], [''], ['09147818'], ['9147821'], ['9148644'], ['core', '9147888'], ['gb', 'gb'],
                      ['gb', 'other'], ['media'], ['9147882'], ['9147884'], ['9147887'], ['9148021'],
                      ['9148034'], ['9149238'], ['9149239'], ['9147856'], ['9148017']):
            with self.subTest(names=names), self.assertRaises(ValueError):
                select(names)
        self.assertEqual({9147888, 9147903}, select(['9147888', '9147903']))
        with self.assertRaises(ValueError):
            prepare({9147882}, {})

    def test_reject_missing_or_failed_observation(self):
        steps, report, valid = metadata()
        validate(steps, report, valid)
        a, b = valid.values()
        for evidence in ({}, {'7/a': a}, {'7/b': b, '7/a': a}, {'7/a': a, '7/b': {'pass': False}}):
            with self.subTest(evidence=evidence), self.assertRaises(ValueError):
                validate(steps, report, evidence)
        steps[0]['scenario'] = report['executions'][0]['scenario'] = 9147888
        steps[0]['position'] = report['executions'][0]['position'] = 4
        name = steps[0]['name'] = '9147888/a'
        entry = report['executions'][0]
        entry['observedRef'] = entry['expectedRef'] = name
        for logout in (None, {'pass': False}):
            with self.subTest(logout=logout), self.assertRaises(ValueError):
                validate(steps, report, {name: dict(a, logout=logout), '7/b': b})

    def test_per_step_counts_and_skips(self):
        steps, report, evidence = metadata()
        for field, value in [('skipped', True), ('requestError', True), ('failed', [1]), ('ordered', False),
                             ('requestId', 8), ('expectedRef', '7/b'), ('observedRef', '7/b'), ('ref', 'b'),
                             ('scenario', 9), ('position', 2), ('fingerprint', 'b' * 64), ('tests', 1),
                             ('status', None), ('status', 600), ('status', 0), ('assertions', 1)]:
            altered = deepcopy(report)
            altered['executions'][0][field] = value
            if field == 'assertions':
                altered['executions'][1][field] = 3
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                validate(steps, altered, evidence)

    def test_reject_incomplete_or_reordered_execution(self):
        steps, report, evidence = metadata()
        a, b = report['executions']
        for entries in ([b, a], [a, a], [a], [a, b, a]):
            with self.assertRaises(ValueError):
                validate(steps, dict(report, executions=entries), evidence)
        for field in ('passed', 'orderVerified', 'assertionsVerified', 'expected', 'actual', 'requestCount',
                      'failures', 'expectedAssertions', 'assertions'):
            with self.subTest(field=field), self.assertRaises(ValueError):
                validate(steps, {**report, field: False if report[field] is True else 11}, evidence)

    def test_anonymous_logout_requires_observed_facts(self):
        observer = Observer('core', 'unused')
        facts = dict(anonymous=True, noSession=True)
        self.assertTrue(observer.check(9147818, 3, {}, {}, facts))
        for bad in ({}, dict(facts, anonymous=False), dict(facts, noSession=False)):
            with self.subTest(facts=bad), self.assertRaises(ValueError):
                observer.check(9147818, 3, {}, {}, bad)

    def test_newman_evidence(self):
        result = subprocess.run(['node', '--test', '--test-reporter=tap', str(STATE / 'order.test.cjs')],
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=60, text=True)
        self.assertEqual(0, result.returncode, result.stdout)
        counts = dict(re.findall(r'^# (\w+) (\d+)$', result.stdout, re.M))
        self.assertGreaterEqual(int(counts['tests']), 20)
        self.assertEqual(counts['tests'], counts['pass'])
        for key in ('fail', 'cancelled', 'skipped', 'todo'):
            self.assertEqual('0', counts[key])

    def test_candidate_must_match_clean_source_and_digest(self):
        with patch('build.git', return_value=' M changed'):
            with self.assertRaises(ValueError):
                revision()
        with tempfile.TemporaryDirectory() as tmp:
            artifact = Path(tmp) / 'candidate.jar'
            artifact.write_bytes(b'first')
            source = dict(commit='1' * 40, tree='2' * 40)
            receipt = dict(**source, jar=sha(artifact))
            with patch('build.revision', return_value=source):
                verify_candidate(artifact, receipt)
                for key in ('commit', 'tree', 'jar'):
                    with self.subTest(key=key), self.assertRaises(ValueError):
                        verify_candidate(artifact, {**receipt, key: 'other'})
                artifact.write_bytes(b'second')
                with self.assertRaises(ValueError):
                    verify_candidate(artifact, receipt)


class PairedEvidenceTest(unittest.TestCase):
    def test_method_selection(self):
        # The backend-regression profile scans *Test and *Tests, including static member classes.
        self.assertFalse(paired.SUITE.endswith(('Test', 'Tests')))
        self.assertTrue(paired.SUITE.endswith('ApifoxContractTest$Business'))
        methods = ['roleLifecycle', 'failedProtocolLabSaveLeavesOriginalValue',
                   'damagedOnvifSettingIsNotSilentlyReplaced', 'labPlaybackRejectsConcurrentAndInactiveReaders']
        self.assertEqual(methods, paired.active_methods(None))
        self.assertEqual(methods[1:3], paired.active_methods(','.join(methods[1:3])))
        for raw in ('', '*', 'roleLifecycle,', 'roleLifecycle,roleLifecycle', 'disabledAccount', 'eventRead'):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                paired.active_methods(raw)

    def test_run_identity(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            expected = dict(commit='1' * 40, tree='2' * 40, contractSha256='3' * 64, selection=['roleLifecycle'])
            identity = run / 'identity.json'
            identity.write_text(json.dumps(dict(expected, nonce='4' * 32)))
            with self.assertRaises(ValueError):
                paired.check_identity(run, expected)
            for exit_code in ('1', '0\n1', ''):
                (run / 'maven.exit').write_text(exit_code)
                with self.subTest(exit_code=exit_code), self.assertRaises(ValueError):
                    paired.check_identity(run, expected)
            (run / 'maven.exit').write_text('0\n')
            self.assertEqual(paired.sha(identity), paired.check_identity(run, expected))
            for key in expected:
                with self.subTest(key=key), self.assertRaises(ValueError):
                    paired.check_identity(run, dict(expected, **{key: 'changed'}))

    def test_container_receipts(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            image, run_id, container = 'sha256:' + 'a' * 64, 'b' * 64, 'c' * 64
            isolation, cleanup = run / 'isolation', run / 'cleanup'
            snapshot = f'{container} {image} none {run_id}\n'
            receipt = f'{container} removed\n'
            isolation.write_text(snapshot)
            with self.assertRaises(ValueError):
                paired.check_container(run, run_id, image)
            cleanup.write_text(receipt)
            paired.check_container(run, run_id, image)
            for value in (snapshot.replace('none', 'bridge'), snapshot.replace(image, 'sha256:' + 'd' * 64),
                          snapshot.replace(run_id, 'old'), snapshot.replace(container, 'short')):
                isolation.write_text(value)
                with self.subTest(snapshot=value), self.assertRaises(ValueError):
                    paired.check_container(run, run_id, image)
            isolation.write_text(snapshot)
            for value in ('', receipt.replace(container, 'e' * 64), receipt.replace('removed', 'failed')):
                cleanup.write_text(value)
                with self.subTest(receipt=value), self.assertRaises(ValueError):
                    paired.check_container(run, run_id, image)

    def test_surefire_selection(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            report = directory / ('TEST-' + paired.SUITE + '.xml')
            root = ET.Element('testsuite', name=paired.SUITE, tests='1', errors='0', skipped='0', failures='0')
            ET.SubElement(ET.SubElement(root, 'properties'), 'property', name='voglander.paired.run', value='new')
            case = ET.SubElement(root, 'testcase', classname=paired.SUITE, name='roleLifecycle')
            ET.ElementTree(root).write(report)
            paired.suite_results(directory, ['roleLifecycle'], 'new')
            for methods, run_id in [(['roleLifecycle'], 'old'), (paired.active_methods(None), 'new')]:
                with self.subTest(methods=methods, run_id=run_id), self.assertRaises(ValueError):
                    paired.suite_results(directory, methods, run_id)
            for tag in ('skipped', 'failure', 'error'):
                node = ET.SubElement(case, tag)
                ET.ElementTree(root).write(report)
                with self.subTest(tag=tag), self.assertRaises(ValueError):
                    paired.suite_results(directory, ['roleLifecycle'], 'new')
                case.remove(node)
            ET.SubElement(root, 'testcase', classname=paired.SUITE, name='roleLifecycle')
            ET.ElementTree(root).write(report)
            with self.assertRaises(ValueError):
                paired.suite_results(directory, ['roleLifecycle'], 'new')

    def test_trace_bindings(self):
        self.assertEqual([44, 5, 5, 8], [len(plan) for plan in paired.PLANS.values()])
        ids = {s.example for plan in paired.PLANS.values() for s in plan if s.example is not None}
        self.assertEqual(14, len(ids))
        for name, plan in paired.PLANS.items():
            rows = [dict(key=s.key, check=s.check, requestCaseId=s.example) for s in plan]
            paired.check_steps(name, rows)
            broken = [rows[:-1], rows[::-1], rows + rows[:1], [dict(rows[0], check='')] + rows[1:]]
            if any(s.example for s in plan):
                broken.append([dict(row, requestCaseId=None) for row in rows])
            for i, changed in enumerate(broken):
                with self.subTest(method=name, change=i), self.assertRaises(ValueError):
                    paired.check_steps(name, changed)


class MockProjectionTest(unittest.TestCase):
    def projection(self, name, digest):
        path = STATE.parent / (name + '-287.json')
        self.assertEqual(digest, sha(path))
        return json.loads(path.read_bytes())

    def test_mvc_and_sdk(self):
        mvc = self.projection('mvc', 'fcc1c18a0ada793ff752c59020c9050b661c11d5b48c4be746bb3c20ca18423d')
        sdk = self.projection('external', 'bc5cf8bc7b507e2f7f8d2ee02ab23b2791504cb8527b99eca6a537da28bb0de1')
        self.assertEqual(mvc['sha256'], sdk['sha256'])
        self.assertEqual((6629203, 6336767), (sdk['projectId'], sdk['branchId']))
        nodes = self.projection('node', 'ee9b9243e08375e028e41586527b67c89a4055414261aa180326b1e429882548')
        self.assertEqual(mvc['sha256'], nodes['sha256'])
        self.assertEqual({9147913: 14, 9147914: 12},
                         {s['id']: len(s['steps']) for s in nodes['scenarioIndex']})
        rows = [row for group in mvc['groups'].values() for row in group]
        self.assertEqual(375, len({row['id'] for row in rows}))
        self.assertEqual(323, len({row['route'] for row in rows}))
        self.assertEqual(115, len({(r['scenarioId'], r['number']) for r in sdk['steps']}))
        # The two node creation steps seed the mock store.
        external = [r for r in sdk['steps'] if r['route'] != 'post /api/v1/mediaNode/insert']
        self.assertEqual(113, len(external))
        self.assertEqual(103, len({r['route'] for r in external}))

    def test_proxy_onvif_and_iptv(self):
        proxy = self.projection('proxy', 'f15eec65f32b7df01a853272eeeba6a89e5701953d7d8140d9e522fbea4d5dad')
        cameras = self.projection('onvif', '926e14539022e03ad0852695fbe464f549e658db6f63e751234cf186ef4e93c7')
        iptv = self.projection('iptv', '75cb8278b33ebe35c89611e3dfc657b24e23b22368b7afe990bb89072a06b842')
        self.assertEqual(proxy['sha256'], cameras['sha256'])
        self.assertEqual(86, len({(s['scenarioId'], s['number']) for s in proxy['steps']}))
        rows = [(case, step) for case, steps in cameras['cases'].items() for step in steps]
        self.assertEqual(339, len({(case, step['step']) for case, step in rows}))
        self.assertEqual(72, len({step['route'] for _, step in rows}))
        self.assertEqual(9185263, iptv['scenario'])
        self.assertEqual(27, len({r['id'] for r in iptv['steps']}))
        self.assertEqual(11, len({r['endpoint'] for r in iptv['steps']}))

    def test_settings_and_internal(self):
        settings = self.projection('settings', '375f29c82de7fdb50330df7cb4b06eae91b61207dd2305c200ae45cb4a1a8ce0')
        routes = [s for case in settings['cases'].values() for s in case]
        self.assertEqual(190, len(routes))
        self.assertEqual(25, len({s['route'] for s in routes}))
        internal = self.projection('internal', 'f0ff288142243b8ec4029991155f751a624e1d58d2e0086cf8450cac0cd1eca0')
        self.assertEqual((6629203, 6336767), (internal['project'], internal['branch']))
        self.assertEqual({f'{case}-{i}' for case, n in [(9186980, 19), (9186981, 6), (9186990, 7)]
                          for i in range(1, n + 1)}, set(internal['steps']))
        self.assertEqual(32, len({r['id'] for r in internal['steps'].values()}))
        anonymous = [internal['steps'][f'9186990-{i}'] for i in (1, 5, 6, 7)]
        self.assertNotIn('accept', anonymous[0])
        self.assertEqual(anonymous[0]['path'], anonymous[1]['path'])
        self.assertEqual(3, len({s['path'] for s in anonymous[1:]}))
        for step in anonymous[1:]:
            self.assertEqual('text/event-stream', step['accept'])
        for step in anonymous:
            self.assertEqual((401, 'application/json', 'code', 600106),
                             (step['http'], step['contentType'], step['field'], step['value']))
            self.assertEqual(anonymous[0]['message'], step['message'])

    def test_asset_and_task_steps(self):
        assets = self.projection('assets', '3704c41174aac8047fb89a518875101fd929a6ff4b0d07aaf31daa80a206ed7c')
        tasks = self.projection('tasks', '6854e1b8fae8932c74ed374aff21b9c831ca5471f0fdea3821e41c3c02067c04')
        self.assertEqual(assets['sha256'], tasks['sha256'])
        for doc, size, count in [(assets, 48, 13), (tasks, 61, 18)]:
            rows = [s for group in doc['cases'].values() for s in group]
            self.assertEqual(size, len(rows))
            self.assertEqual(count, len({s['route'] for s in rows}))

    def test_full_mock_inventory(self):
        import full_mock
        tests = full_mock.read_plan()
        manifest = json.loads(full_mock.PLAN.read_bytes())
        self.assertEqual((451, 516), (len(tests), sum(tests.values())))
        self.assertEqual(125, sum(manifest['supplemental'].values()))
        self.assertEqual(12, len(manifest['projections']))
        self.assertFalse(any(k.endswith(('#privateVisionAndOrphansStayOffThePublicBus',
                                         '#returnsStableSeparatedSampleRowsAndDoesNotAllowWrites')) for k in tests))
        for file, n, routes in [('regions', 61, 14), ('probes', 13, 4)]:
            doc = self.projection(file, manifest['projections'][file + '-287.json'])
            entries = [s for group in doc['cases'].values() for s in group]
            self.assertEqual(n, len(entries))
            self.assertEqual(routes, len({v['route'] for v in entries}))


if __name__ == '__main__':
    unittest.main()
