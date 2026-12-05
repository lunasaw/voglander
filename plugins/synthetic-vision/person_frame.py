"""Bounded, identity-free analysis of an original JPEG sent by the trusted backend."""
from datetime import datetime, timezone
from io import BytesIO
from pathlib import Path
from threading import Lock
from uuid import uuid4

MAX_BYTES = 2_097_152
MAX_PIXELS = 8_847_360


class PersonFrameDetector:
    def __init__(self, weights):
        self.weights = Path(weights) if weights else None
        self._lock = Lock()
        self._model = None

    def box(self, photo):
        from PIL import Image

        if not 4 <= len(photo) <= MAX_BYTES or not photo.startswith(b'\xff\xd8\xff'):
            raise ValueError('Expected bounded JPEG')
        with Image.open(BytesIO(photo), formats=['JPEG']) as original:
            width, height = original.size
            if not 1 <= width * height <= MAX_PIXELS:
                raise ValueError('Invalid camera JPEG size')
            frame = original.convert('RGB')
        if self.weights is None or not self.weights.is_file():
            raise RuntimeError('Person model not configured')
        with self._lock:
            if self._model is None:
                from ultralytics import YOLO
                model = YOLO(str(self.weights.absolute()))
                if model.names.get(0) != 'person':
                    raise RuntimeError('Model class 0 must be person')
                self._model = model
            result, = self._model.predict(frame, classes=[0], conf=.4, verbose=False, device='cpu')
        best = max(result.boxes, key=lambda box: float(box.conf.item()), default=None)
        if best is None:
            return None
        x, y, right, bottom = map(round, map(float, best.xyxy[0]))
        x, y = max(0, min(width - 1, x)), max(0, min(height - 1, y))
        right, bottom = max(x + 1, min(width, right)), max(y + 1, min(height, bottom))
        return {'x': x, 'y': y, 'width': right - x, 'height': bottom - y}, float(best.conf.item())

    def inspect(self, photo, captured_at, store):
        at = datetime.fromisoformat(captured_at)
        if at.tzinfo is None or abs((datetime.now(timezone.utc) - at).total_seconds()) > 90:
            raise ValueError('Invalid camera capture timestamp')
        match = self.box(photo)
        if match is None:
            return {'samples': [{'verdict': 'MISS', 'occurredAt': captured_at}]}
        box, score = match
        still = uuid4().hex + '.jpg'
        store(still, photo)
        return {'samples': [{'verdict': 'HIT', 'occurredAt': captured_at, 'still': still,
                             'box': box, 'clipOffsetMs': 0, 'score': score}]}
