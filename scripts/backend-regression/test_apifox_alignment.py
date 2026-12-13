"""Regression checks for the contract verifier. Run with the same private export, never sample responses."""
import copy
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from verify_apifox import baseline, compare, load_contract, verify_replay
from verify_paired import request_index
from verify_sources import references, response_shape


class AlignmentTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.contract, cls.digest = load_contract()
        cls.index = baseline()

    def test_step_alignment(self):
        rows = compare(self.contract, self.index)
        self.assertEqual(2243, len(rows))
        self.assertEqual(169, len({r['scenario'] for r in rows}))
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

    def test_paired_request_references(self):
        index = request_index(self.contract)
        self.assertEqual(len(self.contract['requestCases']), len(index))
        for field in ('id', 'mockId', 'endpointId', 'responseId'):
            changed = copy.deepcopy(self.contract)
            first, other = changed['requestCases'][:2]
            first[field] = other[field]
            with self.subTest(field=field), self.assertRaises(ValueError):
                request_index(changed)

    def test_promotion_sources_are_endpoint_specific(self):
        sources = references(self.contract)
        self.assertEqual(set(self.contract['promotions']), set(sources))
        changed = copy.deepcopy(self.contract)
        for key, row in sources.items():
            if row['kind'] == 'scenario':
                wrong = next(t for t in sources.values() if t['kind'] == 'scenario' and
                             t['endpointId'] != row['endpointId'])
                changed['promotionSources'][key]['basis'] = wrong['basis']
                with self.assertRaises(ValueError):
                    references(changed)
                break
        else:
            self.fail('No promoted scenario')

    def test_shapes_omit_values(self):
        mocks = {m['id']: m for m in self.contract['mocks']}
        role = mocks[self.contract['bindings']['pair:role:list']]['response']
        _, fields = response_shape(role)
        self.assertEqual(['integer'], fields['$.data.items[].permissions[]'])
        self.assertEqual(['string'], fields['$.data.items[].name'])
        self.assertNotIn('巡检', str(fields))

    def test_type_observer_is_additive(self):
        from runner.observe import instrument, ROOT
        paths = list((ROOT / 'kits').glob('*/summarize.cjs'))
        paths.extend([ROOT / 'kits/onvif/run.cjs', ROOT.parent / 'edge/run.cjs', ROOT.parent / 'map/summarize.cjs'])
        self.assertEqual(9, len(paths))
        for path in paths:
            original = path.read_text()
            result = instrument(original)
            self.assertEqual(1, result.count('observedShape:'))
            self.assertEqual(original.count('run.executions.map'), result.count('run.executions.map'))
            with self.assertRaises(ValueError):
                instrument(result)
            subprocess.run(['node', '--check'], check=True, text=True, input=result)
        with self.assertRaises(ValueError):
            instrument('')

    def test_observer_only_emits_types(self):
        from runner.observe import ROOT
        mocks = {m['id']: m for m in self.contract['mocks']}
        sample = mocks[self.contract['bindings']['pair:role:list']]['response']
        code = (ROOT / 'shape.cjs').read_text() + """
        const raw = require('node:fs').readFileSync(0,'utf8')
        const out = recordShape287({response:{stream: Buffer.from(raw)}, request:{body:{raw}}})
        console.log(JSON.stringify(out))
        """
        data = subprocess.run(['node', '-e', code], input=sample['bodyData'],
                              text=True, capture_output=True, check=True)
        self.assertNotIn('巡检', data.stdout)
        fields = response_shape(sample)[1]
        self.assertEqual({**fields, **{'request' + k[1:]: v for k, v in fields.items()}}, json.loads(data.stdout))

    def test_node_override_is_local_and_inert(self):
        from runner.observe import ROOT, select_node
        image = 'sha256:' + 'a' * 64
        with tempfile.TemporaryDirectory() as tmp:
            destination = Path(tmp)
            for source in (ROOT / 'kits').glob('*/*.sh'):
                (destination / (source.parent.name + '-' + source.name)).write_bytes(source.read_bytes())
            with self.assertRaises(ValueError):
                select_node(destination, 'node:24-bookworm-slim')
            with self.assertRaises(ValueError):
                select_node(ROOT / 'kits', image)
            self.assertEqual(14, select_node(destination, image))
            self.assertFalse(any('node:24-bookworm-slim' in p.read_text() for p in destination.iterdir()))

    def test_reject_empty_evidence(self):
        with self.assertRaises((ValueError, FileNotFoundError)):
            verify_replay(Path(__file__).parent, '0' * 40, '0' * 64, self.index)


if __name__ == '__main__':
    unittest.main()
