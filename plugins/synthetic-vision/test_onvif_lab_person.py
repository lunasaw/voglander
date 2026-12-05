import unittest
from datetime import datetime, timezone
from unittest.mock import patch

from person_frame import PersonFrameDetector
from onvif_lab_person import inspect_lab_person


class OnvifLabPersonTest(unittest.TestCase):
    def test_same_detector_never_returns_or_persists_an_evidence_reference(self):
        detector = PersonFrameDetector(None)
        at = datetime.now(timezone.utc).isoformat()
        person_box = {'x': 1, 'y': 2, 'width': 13, 'height': 27}
        with patch.object(detector, 'box', return_value=(person_box, .81)):
            hit, = inspect_lab_person(detector, b'synthetic', at)['samples']
        self.assertEqual({'verdict': 'HIT', 'occurredAt': at, 'box': person_box, 'score': .81}, hit)
        with patch.object(detector, 'box', return_value=None):
            miss, = inspect_lab_person(detector, b'empty synthetic', at)['samples']
        self.assertEqual({'verdict': 'MISS', 'occurredAt': at}, miss)
