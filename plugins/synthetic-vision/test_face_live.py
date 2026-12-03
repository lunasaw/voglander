import unittest
from face_route import FacePreview, SampleCadence


class FaceLiveContract(unittest.TestCase):
    def test_hit_accelerates_only_that_camera_and_loss_reverts(self):
        schedule = SampleCadence()
        self.assertEqual((3, ('north','studio')), schedule.next())
        schedule.advance(3, ('north','studio'), 'north')
        self.assertEqual((4, ('north',)), schedule.next())
        for second in range(4,8):
            schedule.advance(second, ('north',), 'north')
        self.assertEqual((8, ('north','studio')), schedule.next())
        schedule.advance(8, ('north','studio'), None)
        self.assertEqual((13, ('north','studio')), schedule.next())

    def test_switch_restores_previous_camera_to_normal_interval(self):
        schedule = SampleCadence()
        schedule.advance(3, ('north','studio'), 'north')
        schedule.advance(4, ('north',), 'studio')
        self.assertEqual((5, ('studio',)), schedule.next())
        schedule.advance(5, ('studio',), 'studio')
        schedule.advance(6, ('studio',), 'studio')
        schedule.advance(7, ('studio',), 'studio')
        self.assertEqual((8, ('studio',)), schedule.next())
        schedule.advance(8, ('studio',), 'studio')
        self.assertEqual((9, ('north','studio')), schedule.next())

    def test_only_observed_fixture_camera_can_be_played_and_end_revokes_it(self):
        playback = FacePreview()
        playback.open('run', {'north':'fixture-a','studio':'fixture-b'})
        self.assertIsNone(playback.get('run','north'))
        playback.seen('run','north')
        self.assertEqual('fixture-a', playback.get('run','north'))
        self.assertIsNone(playback.get('other','north'))
        self.assertIsNone(playback.get('run','studio'))
        self.assertIsNone(playback.get('run','another-stream'))
        playback.close('run')
        self.assertIsNone(playback.get('run','north'))
