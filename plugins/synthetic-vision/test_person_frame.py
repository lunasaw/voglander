import json
from datetime import datetime, timezone
from http.server import ThreadingHTTPServer
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from PIL import Image

from person_frame import PersonFrameDetector
from search_ops import api


class PersonFrameTest(unittest.TestCase):
    def setUp(self):
        with BytesIO() as f:
            Image.new('RGB', (64, 48), 'navy').save(f, 'JPEG')
            self.frame = f.getvalue()

    def test_inference_contract_uses_only_person_class_and_original_image(self):
        dummy = SimpleNamespace(xyxy=[[2.0, 6.0, 35.0, 45.0]], conf=SimpleNamespace(item=lambda: .77))
        seen = []
        def predict(image, **opts):
            self.assertEqual((64, 48), image.size)
            self.assertEqual([0], opts['classes'])
            return [SimpleNamespace(boxes=[dummy])]
        with TemporaryDirectory() as directory:
            weights = Path(directory) / 'trusted.pt'
            weights.touch()
            detector = PersonFrameDetector(weights)
            detector._model = SimpleNamespace(predict=predict)
            at = datetime.now(timezone.utc).isoformat()
            result, = detector.inspect(self.frame, at, lambda key, frame: seen.append((key, frame)))['samples']
            self.assertEqual('HIT', result['verdict'])
            self.assertEqual(at, result['occurredAt'])
            self.assertEqual({'x': 2, 'y': 6, 'width': 33, 'height': 39}, result['box'])
            self.assertEqual([(result['still'], self.frame)], seen)
            detector._model = SimpleNamespace(predict=lambda *_args, **_kwargs: [SimpleNamespace(boxes=[])])
            result, = detector.inspect(self.frame, at, lambda *_args: self.fail('MISS produced evidence'))['samples']
            self.assertEqual('MISS', result['verdict'])

    def test_internal_worker_requires_authorization_and_never_accepts_url(self):
        detector = PersonFrameDetector(None)
        app = SimpleNamespace(token='fixture-secret', onvif_person=detector)
        with ThreadingHTTPServer(('127.0.0.1', 0), api(app)) as server:
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                url = f'http://127.0.0.1:{server.server_port}/task-fixture/onvif-person'
                with self.assertRaises(HTTPError) as denied:
                    urlopen(Request(url, data=self.frame, method='POST'))
                self.assertEqual(403, denied.exception.code)
                headers = {'X-Vision-Token': 'fixture-secret', 'Content-Type': 'image/jpeg',
                           'X-Captured-At': datetime.now(timezone.utc).isoformat()}
                with self.assertRaises(HTTPError) as denied:
                    urlopen(Request(url, data=b'rtsp://not-an-image', method='POST', headers=headers))
                self.assertEqual(422, denied.exception.code)
                with patch.object(detector, 'box', return_value=None):
                    with urlopen(Request(url, data=self.frame, method='POST', headers=headers)) as response:
                        self.assertEqual('MISS', json.load(response)['samples'][0]['verdict'])
            finally:
                server.shutdown()
                thread.join()
