"""Regression checks for the contract verifier. Run with the same private export, never sample responses."""
import copy
import os
import unittest

from verify_apifox import baseline, compare, load_contract, unselected_supplements


class AlignmentTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.contract, cls.digest = load_contract()
        cls.index = baseline()

    def test_step_alignment(self):
        rows = compare(self.contract, self.index)
        self.assertEqual(2243, len(rows))
        self.assertEqual(169, len({r['scenario'] for r in rows}))
        self.assertEqual(7242, sum(r["checks"] for r in rows))
        self.assertEqual(9, sum(r['originNormalized'] for r in rows))

    def test_requires_digest(self):
        from unittest.mock import patch
        with patch.dict(os.environ, VOG_APIFOX_SHA256='0' * 64):
            with self.assertRaises(ValueError):
                load_contract()

    def test_incomplete_or_ambiguous_selection(self):
        for change in ('missing', 'duplicate', 'disabled', 'order', 'wrong-id'):
            data = copy.deepcopy(self.contract)
            group = data['scenarioIndex'][0]
            steps = group['steps']
            if change == 'missing':
                steps.pop()
            elif change == 'duplicate':
                data['scenarioIndex'].append(group)
            elif change == 'disabled':
                steps[0]['disable'] = True
            elif change == 'order':
                steps[0], steps[1] = steps[1], steps[0]
            else:
                steps[1]['requestId'] = steps[0]['requestId']
            with self.subTest(change=change), self.assertRaises(ValueError):
                compare(data, self.index)

    def test_request_or_assertion_change_fails_even_for_origin_exceptions(self):
        for scenario, number, field in [(9147818, 1, 'method'), (9147890, 66, 'postProcessors'),
                                        (9148101, 8, 'preProcessors'), (9148107, 5, 'parameters')]:
            data = copy.deepcopy(self.contract)
            group = next(g for g in data['scenarioIndex'] if g['id'] == scenario)
            request = group['steps'][number - 1]['customHttpRequest']
            if field == 'method':
                request['method'] = 'delete'
            elif field == 'parameters':
                request[field]['header'] = []
            else:
                request[field][0]['data'] += ' '
            with self.subTest(scenario=scenario), self.assertRaises(ValueError):
                compare(data, self.index)

    def test_mislinked_endpoint(self):
        for bad_id in (-1, self.contract['scenarioIndex'][0]['steps'][1]['endpointId']):
            data = copy.deepcopy(self.contract)
            data['scenarioIndex'][0]['steps'][0]['endpointId'] = bad_id
            with self.subTest(endpoint=bad_id), self.assertRaises(ValueError):
                compare(data, self.index)

    def test_supplemental_cases_stay_separate(self):
        groups = unselected_supplements(self.contract)
        self.assertEqual([9149238, 9149239], [r['scenario'] for r in groups])
        self.assertEqual(22, sum(r['steps'] for r in groups))
        self.assertEqual(77, sum(r['assertions'] for r in groups))
        with self.assertRaises(ValueError):
            unselected_supplements(dict(self.contract, supplementalScenarios=[]))


if __name__ == '__main__':
    unittest.main()
