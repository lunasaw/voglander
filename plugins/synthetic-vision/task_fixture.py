"""Isolated synthetic capture / archive adapter. Contains no task scheduler or map logic."""
from contextlib import closing
from datetime import datetime, timezone
from math import ceil, isfinite
from pathlib import Path
import hashlib
import logging
import re
import sqlite3
import subprocess
from tempfile import TemporaryDirectory
from threading import Lock, Thread
import time
from uuid import uuid4

from face_route import ACTORS, CAMERAS, HEIGHT, SECONDS, WIDTH, frame_series, prepare_assets
from vision import ffmpeg

LOG = logging.getLogger(__name__)
MEDIA_KEY = re.compile(r'[a-f0-9]{32}\.mp4')
CAMERA_KEY = re.compile(r'[a-z][a-z0-9_-]{0,39}')
FRAME_BYTES = WIDTH * HEIGHT * 3

def utc(timestamp):
    return datetime.fromtimestamp(timestamp, timezone.utc).isoformat()

class FixtureIndex:
    def __init__(self, path):
        self.path = path
        with self.connect() as db, db:
            db.execute("""CREATE TABLE IF NOT EXISTS fixture_clip (
                id TEXT PRIMARY KEY, camera TEXT NOT NULL, begin REAL NOT NULL, end REAL NOT NULL)""")
            db.execute("CREATE INDEX IF NOT EXISTS fixture_clip_time ON fixture_clip(begin,end)")

    def connect(self):
        db = sqlite3.connect(self.path, timeout=5)
        db.row_factory = sqlite3.Row
        return closing(db)

    def record(self, camera, media, begin, end):
        if not CAMERA_KEY.fullmatch(camera) or not MEDIA_KEY.fullmatch(media) or not 0 < end - begin <= SECONDS:
            raise ValueError('Invalid generated fixture clip')
        with self.connect() as db, db:
            db.execute('INSERT INTO fixture_clip VALUES (?,?,?,?)', (media, camera, begin, end))

    def archive(self, begin, end):
        with self.connect() as db:
            return [dict(r) for r in db.execute(
                'SELECT * FROM fixture_clip WHERE begin<? AND end>? ORDER BY begin,camera LIMIT 513', (end, begin))]

    def clip(self, key):
        if not MEDIA_KEY.fullmatch(key):
            return None
        with self.connect() as db:
            row = db.execute('SELECT * FROM fixture_clip WHERE id=?', (key,)).fetchone()
            return dict(row) if row else None

def archive_frames(blob, origin, begin, end):
    """Decode at 1 fps from the requested intersection (not from prior detection results)."""
    first = ceil(max(0, begin - origin))
    relative_end = min(SECONDS, end - origin)
    if first >= relative_end:
        return
    from PIL import Image
    from io import BytesIO
    proc = subprocess.run(ffmpeg(
        '-i', 'pipe:0', '-ss', first, '-t', ceil(relative_end - first),
        '-vf', f'fps=1,scale={WIDTH}:{HEIGHT}', '-pix_fmt', 'rgb24',
        '-threads', 1, '-f', 'rawvideo', 'pipe:1'),
        input=blob, capture_output=True, check=True, timeout=20)
    for i in range(len(proc.stdout)//FRAME_BYTES):
        offset = first + i
        if offset >= relative_end:
            break
        with BytesIO() as output:
            Image.frombytes('RGB', (WIDTH, HEIGHT), proc.stdout[i*FRAME_BYTES:(i+1)*FRAME_BYTES]).save(output, 'JPEG')
            yield offset * 1000, output.getvalue()

class FixtureCapture:
    def __init__(self, face, index, yolo_weights=None):
        self.face = face
        self.index = index
        self.yolo_weights = yolo_weights
        self.yolo = None
        self.model_lock = Lock()
        self.lock = Lock()
        self.running = False
        self.live = {}

    def provision(self):
        with self.lock:
            if self.running:
                return {'running': True, 'started': False}
            if not self.face.enabled():
                raise ValueError('需要固定合成演练素材')
            self.running = True
        Thread(target=self.publish, daemon=True).start()
        return {'running': True, 'started': True}

    def publish(self):
        """Provision test media only. Model execution starts separately, through an explicit task."""
        processes = []
        try:
            from subprocess import PIPE, DEVNULL
            actors = prepare_assets(self.face.assets/'actors.jpg')
            with TemporaryDirectory(prefix='fixture-vision-') as directory:
                for camera in CAMERAS:
                    clip = Path(directory)/f'{camera}.mp4'
                    with subprocess.Popen(ffmpeg(
                        '-f', 'rawvideo', '-pix_fmt', 'rgb24', '-video_size', f'{WIDTH}x{HEIGHT}',
                        '-framerate', 6, '-i', 'pipe:0', '-c:v', 'libx264', '-threads', 1,
                        '-preset', 'ultrafast', '-g', 6, '-pix_fmt', 'yuv420p', '-movflags', '+faststart', clip),
                        stdin=PIPE, stderr=DEVNULL) as encoder:
                        try:
                            for frame in frame_series(actors, camera, 'amber'):
                                encoder.stdin.write(frame)
                            encoder.stdin.close()
                            if encoder.wait(timeout=25) != 0:
                                raise RuntimeError('Fixture encode failed')
                        finally:
                            if encoder.poll() is None:
                                encoder.kill()
                    media_id = uuid4().hex + '.mp4'
                    self.face.evidence('PUT', self.face.token, media_id, clip.read_bytes())
                    processes.append((camera, clip, media_id))

                active = []
                for camera, clip, media_id in processes:
                    stream = 'task_fixture_' + uuid4().hex
                    launch = subprocess.Popen(ffmpeg('-re', '-i', clip, '-c:v', 'copy', '-f', 'flv',
                        f'rtmp://127.0.0.1:11935/vision/{stream}'), stdin=DEVNULL, stdout=DEVNULL, stderr=DEVNULL)
                    source = {'camera': camera, 'stream': stream, 'clip': media_id, 'origin': time.time(), 'process': launch}
                    active.append(source)
                    with self.lock:
                        self.live[stream] = source
                for source in active:
                    if source['process'].wait(timeout=SECONDS + 15) == 0:
                        self.index.record(source['camera'], source['clip'], source['origin'], source['origin'] + SECONDS)
        except Exception:
            LOG.exception('Generated task fixture publication failed')
        finally:
            with self.lock:
                for item in self.live.values():
                    if item['process'].poll() is None:
                        item['process'].terminate()
                self.live.clear()
                self.running = False

    def units(self, window=None):
        if window:
            return [{'camera': clip['camera'], 'unitId': clip['id'][:-4]} for clip in self.index.archive(*window)]
        with self.lock:
            running = tuple(self.live.values())
        if not running:
            return []
        import json
        listing = json.loads(self.face.zlm('getMediaList', self.face.secret, schema='rtsp', app='vision'))
        if listing.get('code') != 0:
            raise OSError('Cannot confirm online fixture sources')
        online = {entry['stream'] for entry in listing.get('data', []) or []}
        return [{'camera': s['camera'], 'unitId': s['stream']} for s in running if s['stream'] in online]

    def online_stream(self, unit):
        with self.lock:
            source = self.live.get(unit)
            return source['stream'] if source and source['process'].poll() is None else None

    def inspect(self, detector, subject, unit, window=None):
        if detector not in ('PERSON', 'SYNTHETIC_FACE') or (detector == 'SYNTHETIC_FACE' and subject not in ACTORS):
            raise ValueError('Unknown synthetic detector')
        if detector == 'PERSON' and subject is not None:
            raise ValueError('Person detection does not take an identity')
        if window:
            item = self.index.clip(unit + '.mp4')
            if item is None:
                raise ValueError('Unknown fixture clip')
            blob = self.face.evidence('GET', self.face.token, item['id'])
            hits = []
            previous_match = False
            for offset, photo in archive_frames(blob, item['begin'], window[0], min(window[1], item['end'])):
                detected = self.detect(photo, detector, subject)
                if detected and not previous_match:
                    identity = f"{item['id']}:{offset}:{detector}:{subject}".encode()
                    still = hashlib.sha256(identity).hexdigest()[:32] + '.jpg'
                    self.face.evidence('PUT', self.face.token, still, photo)
                    hits.append(self.hit(detected, item['begin'] + offset/1000, still, item['id'], offset))
                previous_match = bool(detected)
            return hits

        with self.lock:
            item = self.live.get(unit)
        if item is None or item['process'].poll() is not None:
            return [{'verdict': 'OFFLINE', 'occurredAt': utc(time.time())}]
        photo = self.face.zlm('getSnap', self.face.secret, url=f"rtsp://127.0.0.1:18554/vision/{item['stream']}",
                              timeout_sec=4, expire_sec=0)
        at = time.time()
        detected = self.detect(photo, detector, subject)
        if not detected:
            return [{'verdict': 'MISS', 'occurredAt': utc(at)}]
        still = uuid4().hex + '.jpg'
        self.face.evidence('PUT', self.face.token, still, photo)
        return [self.hit(detected, at, still, item['clip'], min(SECONDS * 1000 - 1, max(0, round((at-item['origin'])*1000))))]

    @staticmethod
    def hit(box_and_score, at, still, clip, offset):
        box, score = box_and_score
        return {'verdict': 'HIT', 'occurredAt': utc(at), 'still': still, 'clip': clip,
                'clipOffsetMs': offset, 'box': dict(zip(('x', 'y', 'width', 'height'), box)), 'score': score}

    def detect(self, photo, detector, subject):
        import cv2
        import numpy as np
        frame = cv2.imdecode(np.frombuffer(photo, np.uint8), cv2.IMREAD_COLOR)
        if frame is None or frame.shape[:2] != (HEIGHT, WIDTH):
            raise ValueError('Missing original fixture frame')
        if detector == 'PERSON':
            if self.yolo_weights is None or not self.yolo_weights.is_file():
                raise ValueError('需要已安装的 YOLO 人形模型')
            with self.model_lock:
                if self.yolo is None:
                    from ultralytics import YOLO
                    self.yolo = YOLO(str(self.yolo_weights.absolute()))
                prediction, = self.yolo.predict(frame, classes=[0], conf=.4, verbose=False, device='cpu')
            best = max(prediction.boxes, key=lambda b: float(b.conf.item()), default=None)
            if best is None:
                return None
            corners, score = best.xyxyn[0], float(best.conf.item())
        else:
            if self.face.matcher is None:
                self.face.preflight()
            reference = np.frombuffer(self.face.store.template(subject), '<f4')
            other = np.frombuffer(self.face.store.template('navy' if subject == 'amber' else 'amber'), '<f4')
            with self.face.mutex:
                verdict, corners, score = self.face.matcher.compare(photo, reference, other)
            if verdict != 'match':
                return None
        x1, y1, x2, y2 = map(float, corners)
        x, y, right, bottom = [round(v) for v in (x1*WIDTH, y1*HEIGHT, x2*WIDTH, y2*HEIGHT)]
        return (x, y, max(1, right-x), max(1, bottom-y)), score

def request_window(data):
    begin, end = data.get('begin'), data.get('end')
    if begin is None and end is None:
        return None
    if any(type(value) not in (int, float) or not isfinite(value) for value in (begin, end)) or not 0 < end-begin <= 3600:
        raise ValueError('Invalid archive window')
    return begin, end
