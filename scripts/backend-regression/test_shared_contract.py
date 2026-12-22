"""Negative cases use the actual reviewed snapshot and never synthesize API responses."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import shared_contract as shared


class SharedContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.raw, cls.meta = shared.release(shared.SHARED)

    def changed(self, edit):
        data = shared.parse(self.raw)
        edit(data)
        raw = json.dumps(data).encode()
        lock = shared.parse(self.meta)
        lock['sha256'] = hashlib.sha256(raw).hexdigest()
        return raw, json.dumps(lock).encode()

    def test_missing_stale_and_wrong_source(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(ValueError, 'Missing'):
                shared.release(Path(folder))
        with self.assertRaisesRegex(ValueError, 'SHA-256'):
            shared.verify((self.raw + b'\n', self.meta))
        with self.assertRaisesRegex(ValueError, 'source'):
            shared.verify(self.changed(lambda d: d.update(branchId=1)))
        lock = shared.parse(self.meta)
        lock['exportSha256'] = '0' * 64
        with self.assertRaisesRegex(ValueError, 'metadata'):
            shared.verify((self.raw, json.dumps(lock).encode()))

    def test_missing_operation_schema_or_binding(self):
        with self.assertRaisesRegex(ValueError, 'schemas'):
            shared.verify(self.changed(lambda d: d['spec']['operations'].pop('550016270')))
        with self.assertRaisesRegex(ValueError, 'unbound'):
            shared.verify(self.changed(lambda d: d['bindings'].update(unknown=-1)))
        with self.assertRaisesRegex(ValueError, 'Duplicate Apifox operation'):
            def duplicate(data):
                a, b = data['endpoints'][:2]
                b.update(method=a['method'], path=a['path'])
            shared.verify(self.changed(duplicate))

    def test_live_backend_inventory_is_covered_even_if_local_hash_is_refreshed(self):
        def change(data):
            next(r for r in data['endpoints'] if r['id'] == 550016270)['method'] = 'put'
        with self.assertRaisesRegex(ValueError, 'POST /api/v1/device-exports'):
            shared.verify(self.changed(change))

    def test_new_api_baseline_route_requires_contract_before_implementation(self):
        with patch.object(shared, 'added_routes', return_value={'POST /unregistered-route'}):
            with self.assertRaisesRegex(ValueError, 'POST /unregistered-route'):
                shared.verify((self.raw, self.meta), base='a' * 40)

    def test_independent_mockmvc_corpus_is_checked(self):
        def wrong_endpoint(data):
            next(m for m in data['mocks'] if m['id'] == 17919733)['apiDetailId'] = 550016273
        with self.assertRaisesRegex(ValueError, 'MockMvc'):
            shared.verify(self.changed(wrong_endpoint))

    def test_replay_is_distinct_from_contract_evidence(self):
        def promote_error(data):
            mock_id = data['bindings']['page:Analytics:failed']
            next(m for m in data['mocks'] if m['id'] == mock_id).pop('replayOnly', None)
        with self.assertRaisesRegex(ValueError, 'Undeclared HTTP'):
            shared.verify(self.changed(promote_error))

    def test_reject_missing_business_route_even_if_not_in_runtime(self):
        def omit_route(data):
            next(e for e in data['endpoints'] if e['path'] == '/api/v1/recording-plans')['path'] += '/missing'
        with self.assertRaisesRegex(ValueError, 'recording-plans'):
            shared.verify(self.changed(omit_route))

    def test_partial_page_cannot_be_used_as_a_full_response(self):
        def promote(data):
            mock_id = data['bindings']['pair:role:list']
            next(m for m in data['mocks'] if m['id'] == mock_id).pop('replayOnly', None)
        with self.assertRaisesRegex(ValueError, 'total'):
            shared.verify(self.changed(promote))

    def test_reject_incorrect_field_type_and_null(self):
        for replacement in (None, 'integer'):
            def change(data):
                mock_id = data['bindings']['page:SystemRole:list']
                rule = next(m for m in data['mocks'] if m['id'] == mock_id)
                body = json.loads(rule['response']['bodyData'])
                body['data']['total'] = replacement
                rule['response']['bodyData'] = json.dumps(body)
            with self.assertRaisesRegex(ValueError, 'total'):
                shared.verify(self.changed(change))

    def test_rejected_install_preserves_previous_files(self):
        source = shared.SHARED
        with tempfile.TemporaryDirectory() as folder, patch.object(shared, 'SHARED', Path(folder)):
            shared.install(source, hashlib.sha256(self.raw).hexdigest())
            with self.assertRaisesRegex(ValueError, 'SHA-256'):
                shared.install(source, '0' * 64)
            self.assertEqual(shared.release(Path(folder)), (self.raw, self.meta))


if __name__ == '__main__':
    unittest.main()
