"""Only metadata and the authenticated, external Apifox export are used as test inputs."""
import unittest

from selection import select, prepare


class SelectionTests(unittest.TestCase):
    def test_mixed_groups(self):
        batches = prepare(select(['9147888', '9148101', '9147903']))
        self.assertEqual({'core', 'map'}, set(batches))
        for batch in batches.values():
            for step in batch:
                self.assertNotIn('/tianyan/', step['request']['url'])
        self.assertEqual(['9147888/vgl-4', '9147903/vgl-5', '9147903/vgl-6', '9148101/vgl4-step-11'],
                         [s['name'] for b in batches.values() for s in b if s['observe']])

    def test_anonymous_lab_observer(self):
        steps = prepare(select(['9147859']))['core']
        self.assertEqual([1, 7, 8], [s['position'] for s in steps if s['scenario'] == 9147856])
        self.assertEqual(10, sum(s['observe'] for s in steps))
        for s in steps:
            if s['observe']:
                self.assertEqual(9147859, s['scenario'])
                self.assertFalse(any(h['key'].lower() == 'authorization' for h in s['request']['header']))

    def test_real_step_ids_and_setup(self):
        batches = prepare(select(['9147883', '9147930', '9148020']))
        self.assertIn('9148017/vgl4-step-8', [s['name'] for s in batches['gb']])
        selected = [s['name'] for s in batches['core'] if s['observe']]
        self.assertEqual(11, len(set(selected)))
        self.assertIn('9147883/vgl-10', selected)
        self.assertIn('9147930/vgl-4', selected)
        self.assertIn('9147930/vgl4-step-4', selected)


if __name__ == '__main__':
    unittest.main()
