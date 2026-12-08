import unittest
from fixture import FPS, FRAMES, ROWS, render, detect


class PixelContract(unittest.TestCase):
    def test_detection_depends_on_frame_pixels_not_clock_or_sample_id(self):
        for detector in ROWS:
            with self.subTest(detector=detector):
                self.assertIsNone(detect(render(detector, 0), detector))
                self.assertIsNone(detect(render(detector, 9), detector))  # Same-color negative decoy.
                first = detect(render(detector, 16), detector)
                second = detect(render(detector, 28), detector)
                self.assertIsNotNone(first)
                self.assertIsNotNone(second)
                self.assertGreater(second[0], first[0])  # Motion inferred wholly from the decoded pixels.
                self.assertIsNone(detect(render(detector, FRAMES-1), detector))

    def test_other_shape_is_not_a_match(self):
        for detector, other in (ROWS, ROWS[::-1]):
            with self.subTest(detector=detector):
                self.assertIsNone(detect(render(other, 20), detector))


if __name__ == '__main__':
    unittest.main()
