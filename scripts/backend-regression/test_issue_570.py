"""Offline checks for both reviewed inventories. No Spring process or HTTP traffic."""
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import inventory
import shared_contract


class RouteInventory(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        raw, lock = shared_contract.release(shared_contract.SHARED)
        if hashlib.sha256(raw).hexdigest() != shared_contract.parse(lock)['sha256']:
            raise ValueError('Apifox snapshot SHA-256 mismatch')
        contract = shared_contract.parse(raw)
        cls.flows = {row['method'].upper() + ' ' + row['path'] for row in contract['endpoints']
                     if row['path'].startswith('/api/v1/vision/plugin-flows/')
                     and contract['spec']['operations'][str(row['id'])]['status'] != 'obsolete'}
        current, cls.probes = inventory.reviewed_inventory()
        cls.base = deepcopy(current)
        for key in cls.flows:
            cls.base['routes'].pop(key, None)
        cls.expanded = deepcopy(cls.base)
        cls.expanded['routes'].update({key: ['backend', 'default-backend'] for key in cls.flows})

    def read(self, data):
        with tempfile.TemporaryDirectory() as folder, patch.object(inventory, 'HERE', Path(folder)):
            (Path(folder) / 'runtime.json').write_text(data if isinstance(data, str) else json.dumps(data))
            return inventory.reviewed_inventory()

    def test_both_reviewed_inventories(self):
        self.assertEqual(len(self.flows), 8)
        for source, distinct, backend, default in [(self.base, 444, 442, 401), (self.expanded, 452, 450, 409)]:
            with self.subTest(distinct=distinct):
                registered, original = self.read(source)
                self.assertEqual(original, self.probes)
                self.assertEqual(len(original['routes']), 33)
                self.assertEqual(registered, source)
                self.assertEqual(inventory.reviewed_counts(registered),
                                 {'distinct': distinct, 'backend': backend, 'default-backend': default})
                reordered = deepcopy(source)
                for roles in reordered['routes'].values():
                    roles.reverse()
                self.read(json.dumps(reordered, sort_keys=True, indent=2))

    def test_reject_partial_changes_and_method_replacement(self):
        for key in self.flows:
            partial = deepcopy(self.expanded)
            del partial['routes'][key]
            self.assertRaises(ValueError, self.read, partial)
        for source in (self.base, self.expanded):
            changed = deepcopy(source)
            routes = changed['routes']
            key = next(k for k in routes if k.startswith('GET ') and k not in self.probes['routes'])
            roles = routes.pop(key)
            self.assertRaises(ValueError, self.read, changed)
            routes['PATCH ' + key.split(' ', 1)[1]] = roles
            self.assertEqual(len(routes), len(source['routes']))
            self.assertRaises(ValueError, self.read, changed)

    def test_reject_swapped_roles_flags_and_duplicate_keys(self):
        for source in (self.base, self.expanded):
            changed = deepcopy(source)
            routes = changed['routes']
            single = next(k for k, roles in routes.items() if roles == ['backend'])
            both = next(k for k, roles in routes.items() if len(roles) == 2)
            routes[single], routes[both] = routes[both], routes[single]
            self.assertRaises(ValueError, self.read, changed)
            for name in ('backend', 'default-backend'):
                changed = deepcopy(source)
                flag = next(iter(changed[name]))
                changed[name][flag] = str(changed[name][flag] != 'true').lower()
                self.assertRaises(ValueError, self.read, changed)
            changed = deepcopy(source)
            changed['routes'][single].append('backend')
            self.assertRaises(ValueError, self.read, changed)
            duplicate = '{"backend":' + json.dumps(source['backend']) + ',' + json.dumps(source)[1:]
            self.assertRaises(ValueError, self.read, duplicate)

    def test_reject_missing_and_unregistered_probes(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(inventory, 'ROOT', Path(folder)):
            path = Path(folder) / 'voglander-web/src/test/resources/runtime-routes-v1.json'
            path.parent.mkdir(parents=True)
            probes = deepcopy(self.probes)
            _, status = probes['routes'].popitem()
            path.write_text(json.dumps(probes))
            self.assertRaises(ValueError, self.read, self.base)
            probes['routes'][next(iter(self.flows))] = status
            path.write_text(json.dumps(probes))
            self.assertRaises(ValueError, self.read, self.base)

    def test_spring_must_match_each_profile_and_selected_version(self):
        for source, other in [(self.base, self.expanded), (self.expanded, self.base)]:
            registered, _ = self.read(source)
            profiles = ('backend', 'default-backend')
            expected = [{k for k, roles in source['routes'].items() if p in roles} for p in profiles]
            with patch.object(inventory, 'capture', side_effect=expected) as capture:
                self.assertEqual(inventory.registered_counts(registered, None), inventory.reviewed_counts(registered))
                self.assertEqual([call.args[0] for call in capture.call_args_list], [source[p] for p in profiles])
            for index, name in enumerate(profiles):
                wrong_version = {k for k, roles in other['routes'].items() if name in roles}
                same_size = expected[index].copy()
                same_size.pop()
                same_size.add(next(iter(expected[1 - index] - expected[index])))
                for mismatch in (wrong_version, same_size):
                    actual = expected.copy()
                    actual[index] = mismatch
                    with patch.object(inventory, 'capture', side_effect=actual):
                        self.assertRaisesRegex(ValueError, name + ' missing ', inventory.registered_counts, registered, None)


if __name__ == '__main__':
    unittest.main()
