"""#287 offline CI. Exercise only selection and evidence rules, never private API data."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent / 'state'))
from selection import plans, positions, select, targets
from replay import validate
from verify_paired import active_methods


def execution(name):
    return dict(observedRef=name, ordered=True, requestError=False, skipped=False, failed=[], assertions=2)


class StateEvidenceTests(unittest.TestCase):
    def test_reviewed_inventory(self):
        self.assertEqual(57, len(targets))
        self.assertEqual(249, sum(map(len, targets.values())))
        self.assertEqual(set(targets), select(list(plans)))
        for n, chosen in targets.items():
            self.assertEqual(len(chosen), len(set(chosen)))
            if n in positions:
                self.assertTrue(set(chosen) <= positions[n])

    def test_suspended_and_ambiguous_selection(self):
        for names in ([], [''], ['9147821'], ['9148644'], ['core', '9147888'], ['gb', 'other'], ['gb', 'gb']):
            with self.subTest(names=names), self.assertRaises(ValueError):
                select(names)
        self.assertTrue({2, 3}.isdisjoint(positions[9147888]))
        self.assertTrue({5, 6}.isdisjoint(positions[9148101]))
        self.assertEqual({9147888, 9147903}, select(['9147888', '9147903']))

    def test_private_method_filter(self):
        self.assertEqual(['disabledAccount'], active_methods('disabledAccount'))
        for raw in ('', '*', 'disabledAccount,disabledAccount', 'eventRead', 'stoppedTianyanTaskIsIdempotent'):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                active_methods(raw)

    def test_reject_missing_or_failed_observation(self):
        steps = [dict(name=n, tests=2, observe=True) for n in ('a', 'b')]
        report = dict(passed=True, assertions=4, executions=[execution(n) for n in ('a', 'b')])
        passed = {'pass': True}
        validate(steps, report, {'a': passed, 'b': passed})
        for evidence in ({}, {'a': passed}, {'b': passed, 'a': passed}, {'a': passed, 'b': {'pass': False}}):
            with self.subTest(evidence=evidence), self.assertRaises(ValueError):
                validate(steps, report, evidence)

    def test_per_step_counts_and_skips(self):
        steps = [dict(name=n, tests=2, observe=True) for n in ('a', 'b')]
        evidence = {n: {'pass': True} for n in ('a', 'b')}
        for field in ['skipped', 'requestError', 'failed', 'assertions']:
            report = dict(passed=True, assertions=4, executions=[execution('a'), execution('b')])
            if field == 'assertions':
                report['executions'][0][field] = 1
                report['executions'][1][field] = 3
            else:
                report['executions'][0][field] = True
            with self.subTest(field=field), self.assertRaises(ValueError):
                validate(steps, report, evidence)

    def test_reject_incomplete_or_reordered_execution(self):
        steps = [dict(name=n, tests=2, observe=True) for n in ('a', 'b')]
        evidence = {n: {'pass': True} for n in ('a', 'b')}
        for names, total, ok in [('ba', 4, True), ('aa', 4, True), ('a', 4, True), ('ab', 3, True), ('ab', 4, False)]:
            report = dict(passed=ok, assertions=total, executions=[execution(n) for n in names])
            with self.subTest(report=report), self.assertRaises(ValueError):
                validate(steps, report, evidence)


if __name__ == '__main__':
    unittest.main()
