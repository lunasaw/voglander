"""Only metadata and the authenticated, external Apifox export are used as test inputs."""
import unittest

from selection import select, plans, prepare, readbacks
from verify_apifox import load_contract


class SelectionTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.contract, _ = load_contract()

    def test_selected_inventory(self):
        expected = {
            'core': (32, 422, 1359, 177), 'settings': (5, 73, 249, 23), 'corrupt': (2, 12, 40, 2),
            'network': (1, 8, 28, 2), 'gb': (3, 59, 169, 5), 'onvif': (7, 162, 491, 13),
            'cloud': (1, 24, 67, 4), 'map': (1, 5, 15, 1),
        }
        batches = prepare(select(plans), self.contract)
        self.assertEqual(expected, {k: (len(plans[k]), len(b), sum(s['tests'] for s in b),
                                       sum(s['observe'] for s in b)) for k, b in batches.items()})
        steps = [s for batch in batches.values() for s in batch]
        self.assertEqual(765, len({s['requestId'] for s in steps}))
        self.assertEqual({9147856, 9148017}, {s['scenario'] for s in steps} - select(plans))
        self.assertEqual(7, len(readbacks(self.contract)))

    def test_setup_is_not_an_extra_observation(self):
        steps = prepare({9147967}, self.contract)['settings']
        self.assertEqual([9147966, 9147967], list(dict.fromkeys(s['scenario'] for s in steps)))
        self.assertEqual({9147967}, {s['scenario'] for s in steps if s['observe']})
        self.assertEqual({9148023}, {s['scenario'] for s in prepare({9148023}, self.contract)['gb']})


    def test_mixed_groups(self):
        batches = prepare(select(['9147888', '9148101', '9147903']), self.contract)
        self.assertEqual({'core', 'map'}, set(batches))
        for batch in batches.values():
            for step in batch:
                self.assertNotIn('/tianyan/', step['request']['url'])
        self.assertEqual(['9147888/vgl-4', '9147903/vgl-5', '9147903/vgl-6', '9148101/vgl4-step-11'],
                         [s['name'] for b in batches.values() for s in b if s['observe']])

    def test_anonymous_lab_observer(self):
        steps = prepare(select(['9147859']), self.contract)['core']
        self.assertEqual([1, 7, 8], [s['position'] for s in steps if s['scenario'] == 9147856])
        self.assertEqual(10, sum(s['observe'] for s in steps))
        for s in steps:
            if s['observe']:
                self.assertEqual(9147859, s['scenario'])
                self.assertFalse(any(h['key'].lower() == 'authorization' for h in s['request']['header']))

    def test_real_step_ids_and_setup(self):
        batches = prepare(select(['9147883', '9147930', '9148020']), self.contract)
        self.assertIn('9148017/vgl4-step-8', [s['name'] for s in batches['gb']])
        selected = [s['name'] for s in batches['core'] if s['observe']]
        self.assertEqual(11, len(set(selected)))
        self.assertIn('9147883/vgl-10', selected)
        self.assertIn('9147930/vgl-4', selected)
        self.assertIn('9147930/vgl4-step-4', selected)


if __name__ == '__main__':
    unittest.main()
