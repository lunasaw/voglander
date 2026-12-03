import tempfile
import unittest
from pathlib import Path
from face_route import CAMERAS, SECONDS, FaceStore, SampleCadence, fixture_role


class FiveCameraContract(unittest.TestCase):
    def test_distinct_observation_windows_with_blind_gaps(self):
        self.assertEqual(len(CAMERAS), 5)
        windows=[]
        for camera in CAMERAS:
            seconds=[s for s in range(SECONDS) if fixture_role(camera, 'amber',s)[0]=='amber']
            self.assertTrue(seconds)
            windows.append((min(seconds),max(seconds)))
        for prev,after in zip(windows,windows[1:]):
            self.assertGreaterEqual(after[0]-prev[1],4)
        self.assertGreaterEqual(SECONDS,80)

    def test_other_cameras_do_not_accelerate(self):
        scheduler=SampleCadence()
        scheduler.advance(3,CAMERAS,CAMERAS[0])
        self.assertEqual(scheduler.next(),(4,(CAMERAS[0],)))
        self.assertEqual([scheduler.due[c] for c in CAMERAS[1:]],[8]*4)

    def test_replay_uses_capture_clock_not_the_planned_sampling_tick(self):
        with tempfile.TemporaryDirectory() as work:
            store = FaceStore(Path(work)/'face.db')
            store.enroll('amber','actor',b'vector','face.jpg','v1')
            run = store.start('amber')
            store.mark_stream_origin(run, 500)
            store.record(run,18,521.25,'studio','reacquired','proof.jpg',None,.8,'v1')
            event=store.get(run)['events'][0]
            self.assertEqual(18,event['elapsed'])
            self.assertEqual(21.25,event['mediaOffset'])

    def test_late_round_drops_stale_ticks_instead_of_catching_up(self):
        scheduler=SampleCadence()
        scheduler.advance(3,CAMERAS,'north')
        self.assertEqual((12,CAMERAS),scheduler.next(now=12))
        scheduler.advance(12,CAMERAS,'north')
        self.assertEqual((13,('north',)),scheduler.next(now=12))
