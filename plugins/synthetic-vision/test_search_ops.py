import unittest
from search_ops import uncovered, window, character

class SearchContract(unittest.TestCase):
    def test_boundaries(self):
        self.assertEqual([(0, 2), (5, 6), (9, 10)], uncovered(0, 10, [(2, 5), (6, 8), (7, 9)]))
        self.assertEqual([], uncovered(0, 10, [(-1, 3), (3, 15)]))
        self.assertEqual([(0, 10)], uncovered(0, 10, []))
        self.assertEqual((2., 8.), window(2, 8))
        for args in [(3, 2), (False, 3), (1, 4000), (float('nan'), 2)]:
            with self.assertRaises(ValueError):
                window(*args)
        self.assertEqual('atlas', character(' 阿特拉斯 '))
        with self.assertRaises(ValueError):
            character('unknown')

    def test_hits_do_not_merge_across_cameras(self):
        from search_ops import merge_hits
        base = dict(offset=2.25, id='original', score=.8)
        data = [base | dict(camera='north', at=2, until=3),
                base | dict(camera='south', at=2.5, until=4),
                base | dict(camera='north', at=3.25, until=4, id='next', score=.9)]
        out = merge_hits(data)
        self.assertEqual(2, len(out))
        self.assertEqual(('original', 4, .9), (out[0]['id'], out[0]['until'], out[0]['score']))

    def test_one_failed_online_camera_does_not_hide_other_results(self):
        from unittest.mock import Mock
        from search_ops import Workspace
        app = Workspace.__new__(Workspace)
        app.cameras = Mock(return_value=[{'id': 'north', 'online': True},
                                        {'id': 'studio', 'online': True},
                                        {'id': 'south', 'online': False, 'unknown': False}])
        app.progress = Mock()
        app.record_event = Mock()
        app.snap = Mock(side_effect=lambda cam, _: cam | {'state': 'hit' if cam['id'] == 'north' else 'failed', 'at': 25})
        app.online({'id': 'job', 'role': 'atlas', 'created': 20})
        last_update = app.progress.call_args_list[-2].kwargs
        self.assertEqual(['hit', 'failed', 'offline'], [cam['state'] for cam in last_update['rows']])
        self.assertEqual(2, last_update['done'])
        self.assertEqual(1, last_update['failed'])
        app.progress.assert_called_with('job', state='partial')

    def test_zlm_html_error_does_not_create_evidence(self):
        from unittest.mock import patch
        from search_ops import Workspace
        app = Workspace.__new__(Workspace)
        app.secret = 'test-secret'
        app.streams = {'north': 'local'}
        with patch('search_ops.zlm', return_value=b'<html>placeholder</html>'), patch('search_ops.evidence') as store:
            with self.assertLogs('search_ops', level='ERROR'):
                result = app.snap({'id': 'north'}, 'atlas')
        self.assertEqual('failed', result['state'])
        store.assert_not_called()

    def test_event_rows_are_recoverable_and_idempotent(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from unittest.mock import patch
        from search_ops import Workspace
        job = {'id': 'frozen-job', 'mode': 'online', 'role': 'atlas'}
        with TemporaryDirectory() as tmp, patch('search_ops.Thread.start'):
            app = Workspace(Path(tmp), 'isolated', 'isolated')
            app.record_event(job, 'north', 'hit', 123., 'fixture.jpg',
                             score=.91, box=[.1,.2,.6,.7])
            app.record_event(job, 'north', 'hit', 123., 'fixture.jpg')
            app.record_event(job, 'studio', 'failed', 124.)
            again = Workspace(Path(tmp), 'isolated', 'isolated')
            events = again.evidence_events(999999)
            self.assertEqual(['failed','hit'], [e['verdict'] for e in events])
            self.assertEqual('fixture.jpg', events[1]['evidence'])
            self.assertEqual([.1,.2,.6,.7], events[1]['box'])
            self.assertEqual([events[1]], again.evidence_events(events[0]['id']))
