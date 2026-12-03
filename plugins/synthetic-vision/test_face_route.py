import tempfile
import unittest
from pathlib import Path

from face_route import FaceStore, advance


class FaceRouteContract(unittest.TestCase):
    def test_miss_is_not_a_position_and_errors_do_not_count_as_two_misses(self):
        camera, misses, event = advance(None, 0, {'north': 'match','studio':'different'})
        self.assertEqual(('north',0,'locked'), (camera,misses,event))
        camera, misses, event = advance(camera, misses, {'north':'empty','studio':'different'})
        self.assertEqual(('north',1,None),(camera,misses,event))
        camera, misses, event = advance(camera, misses, {'north':'failed','studio':'empty'})
        self.assertEqual(('north',1,'unavailable'),(camera,misses,event))
        camera, misses, event = advance(camera, misses, {'north':'empty','studio':'different'})
        self.assertEqual((None,0,'lost'),(camera,misses,event))
        self.assertEqual(('studio',0,'reacquired'),
            advance(camera,misses,{'north':'empty','studio':'match'}, seen=True))

    def test_two_cameras_matching_is_uncertain(self):
        self.assertEqual((None,0,'uncertain'), advance(None,0,{'north':'match','studio':'match'}))

    def test_templates_and_observations_persist_but_features_are_never_public(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/'faces.db'
            store = FaceStore(path)
            store.enroll('amber','演练 A',b'1248','sample.jpg','v1')
            run = store.start('amber')
            store.record(run,5,22,'north','locked','proof.jpg',[.1,.2,.6,.7],.9, 'v1')
            again = FaceStore(path)
            job = again.get(run)
            self.assertEqual('failed',job['status'])
            self.assertEqual('proof.jpg',job['events'][0]['evidence'])
            self.assertNotIn('feature',again.roster()[0])
            self.assertEqual(b'1248',again.template('amber'))
