"""Continuous synthetic sources, ZLM native snapshots, and durable archive searches."""
from concurrent.futures import ThreadPoolExecutor, as_completed
from contextlib import closing
import csv
import hmac
import io
import json
import logging
import math
import os
from pathlib import Path
import re
import sqlite3
import subprocess
from tempfile import TemporaryDirectory
from threading import Event, Lock, Thread
import time
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, build_opener, ProxyHandler
from uuid import uuid4
from http.server import ThreadingHTTPServer

from fixtures import CHARACTERS, FPS, SIZE, SOURCES, scene
from vision import Club, ROOT, UUID, ffmpeg, handler

LOG = logging.getLogger(__name__)
ZLM = 'http://127.0.0.1:18082/index/api/'
EVIDENCE = 'http://127.0.0.1:18181/internal/vision-evidence/'
LOC = {'north': (29, 19), 'studio': (72, 43), 'south': (39, 78)}
SEGMENT_SECONDS = 8
RETENTION = 3600
MAX_BYTES = 8 * 1024 * 1024
NET = build_opener(ProxyHandler({}))
MODEL_LOCK = Lock()
MODEL = None


def window(start, end):
    if (type(start) not in (int, float) or type(end) not in (int, float)
            or not math.isfinite(start) or not math.isfinite(end) or not 0 < end-start <= 3600):
        raise ValueError('选择有效的起止时间，单次最长一小时')
    return float(start), float(end)


def character(name):
    if not isinstance(name, str):
        raise ValueError('请选择内置合成角色')
    name = name.strip().lower()
    if name in CHARACTERS:
        return name
    for key, info in CHARACTERS.items():
        if info[0] == name:
            return key
    raise ValueError('请选择内置合成角色')


def uncovered(start, end, intervals):
    gaps = []
    mark = start
    for a, b in sorted(intervals):
        a, b = max(start, a), min(end, b)
        if b <= a:
            continue
        if a > mark:
            gaps.append((mark, a))
        mark = max(mark, b)
    if mark < end:
        gaps.append((mark, end))
    return gaps


def read(request, limit=MAX_BYTES, timeout=15):
    with NET.open(request, timeout=timeout) as response:
        data = response.read(limit+1)
    if len(data) > limit:
        raise ValueError('证据超过尺寸上限')
    return data


def zlm(api, secret, **parameters):
    return read(ZLM + api + '?' + urlencode(dict(parameters, secret=secret)), timeout=14)


def evidence(method, token, identifier, data=None):
    return read(Request(EVIDENCE + identifier, data=data, method=method, headers={
        'X-Vision-Token': token, 'Content-Type': 'application/octet-stream'}))


def detect(frames, target):
    global MODEL
    import numpy as np
    from ultralytics import YOLO
    index = list(CHARACTERS).index(target)
    with MODEL_LOCK:
        if MODEL is None:
            MODEL = YOLO(str(ROOT / 'weights.pt'))
        predictions = MODEL.predict([np.asarray(x)[:, :, ::-1].copy() for x in frames],
                                    imgsz=SIZE, conf=.50, verbose=False, device='cpu')
        results = []
        for result in predictions:
            boxes = [box for box in result.boxes if int(box.cls.item()) == index]
            best = max(boxes, key=lambda box: float(box.conf.item()), default=None)
            results.append(None if best is None else {
                'box': [round(float(v), 5) for v in best.xyxyn[0]],
                'score': round(float(best.conf.item()), 3)})
        return results


def merge_hits(rows):
    merged = []
    last = {}
    for row in sorted(rows, key=lambda x: (x['at'], x['camera'])):
        prev = last.get(row['camera'])
        if prev is not None and row['at'] <= prev['until'] + .5:
            prev['until'] = max(prev['until'], row['until'])
            prev['score'] = max(prev['score'], row['score'])
        else:
            current = dict(row)
            last[row['camera']] = current
            merged.append(current)
    return merged


def archive_hits(blob, segment, start, end, target):
    """Decode only the intersection; output clip-relative and UTC timestamps."""
    from PIL import Image
    clip_start = segment['begin']
    lower, upper = max(0, start-clip_start), min(end, segment['end'])-clip_start
    if lower >= upper:
        return []
    # Seek to the first sample at/after the requested start, so no result falls outside the query.
    first = math.ceil(lower * FPS - 1e-6) / FPS
    if first >= upper:
        return []
    raw = subprocess.run(ffmpeg('-i', 'pipe:0', '-ss', first, '-t', upper-first,
                                '-vf', f'fps={FPS},scale={SIZE}:{SIZE}', '-pix_fmt', 'rgb24',
                                '-threads', 1, '-f', 'rawvideo', 'pipe:1'), input=blob, check=True,
                         capture_output=True, timeout=20).stdout
    block = SIZE*SIZE*3
    frames = [Image.frombytes('RGB', (SIZE, SIZE), raw[i:i+block]) for i in range(0, len(raw), block)]
    if not frames:
        return []
    spans = []
    current = None
    for i, detection in enumerate(detect(frames, target)):
        offset = first + i/FPS
        if offset >= upper:
            break
        if detection is None:
            current = None
        elif current is None:
            current = {'id': segment['id'], 'camera': segment['camera'], 'offset': offset,
                       'at': clip_start+offset, 'until': clip_start+offset, **detection}
            spans.append(current)
        else:
            current['until'] = clip_start + offset
            current['score'] = max(current['score'], detection['score'])
    return spans


class Workspace(Club):
    def __init__(self, root, token, secret):
        super().__init__(root)
        self.token, self.secret = token, secret
        self.streams = {key: 'vision_' + key + '_' + uuid4().hex for key in SOURCES}
        self.shutdown = Event()
        self.events = []
        self.log_lock = Lock()
        with closing(self.connect()) as db, db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS history(id TEXT PRIMARY KEY, camera TEXT NOT NULL,
                    begin REAL NOT NULL,end REAL NOT NULL,indexed REAL NOT NULL);
                CREATE INDEX IF NOT EXISTS vision_history_time ON history(camera,begin,end);
                CREATE TABLE IF NOT EXISTS search_job(id TEXT PRIMARY KEY, mode TEXT, role TEXT,
                    state TEXT, created REAL, begin REAL, end REAL, rows TEXT DEFAULT '[]',
                    gaps TEXT DEFAULT '[]', planned INTEGER DEFAULT 0, done INTEGER DEFAULT 0,
                    failed INTEGER DEFAULT 0, error TEXT DEFAULT '');
                UPDATE search_job SET state='queued',rows='[]',planned=0,done=0,failed=0,gaps='[]'
                    WHERE mode='offline' AND state='running';
                UPDATE search_job SET state='failed',error='服务重启，请重新抓拍'
                    WHERE mode='online' AND state IN ('queued','running');
                CREATE TABLE IF NOT EXISTS search_photo(id TEXT PRIMARY KEY, created REAL NOT NULL);
                CREATE TABLE IF NOT EXISTS recognition_event (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, job TEXT NOT NULL, mode TEXT NOT NULL,
                    source TEXT NOT NULL, role TEXT NOT NULL, verdict TEXT NOT NULL, at REAL NOT NULL,
                    evidence TEXT NOT NULL DEFAULT '', offset REAL NOT NULL DEFAULT 0,
                    score REAL, box TEXT NOT NULL DEFAULT '[]', model TEXT NOT NULL,
                    UNIQUE(job, source, verdict, at, evidence)
                );
                CREATE INDEX IF NOT EXISTS recognition_event_time ON recognition_event(at, id);
                """)
        self.face_route = None
        if os.getenv('VOG_FACE_ROUTE_ENABLED') == 'true':
            from face_route import FaceRoute
            self.face_route = FaceRoute(root, Path(os.getenv('VOG_FACE_ASSETS_DIR', str(ROOT/'face_assets'))),
                                        token, secret, evidence, zlm)
        from person_frame import PersonFrameDetector
        self.onvif_person = PersonFrameDetector(os.getenv('VOG_VISION_PERSON_WEIGHTS'))
        self.task_fixture = None
        if self.face_route and os.getenv('VOG_VISION_TASK_FIXTURES') == 'true':
            from task_fixture import FixtureCapture, FixtureIndex
            weights = os.getenv('VOG_VISION_PERSON_WEIGHTS')
            self.task_fixture = FixtureCapture(self.face_route, FixtureIndex(root/'task-fixtures.sqlite'),
                                               Path(weights) if weights else None)
        self.online_thread = Thread(target=self.consume, args=('online',), daemon=True)
        self.archive_thread = Thread(target=self.consume, args=('offline',), daemon=True)
        self.online_thread.start()
        self.archive_thread.start()
        for camera in SOURCES:
            Thread(target=self.source, args=(camera,), daemon=True).start()
        Thread(target=self.retention, daemon=True).start()

    def event(self, summary):
        with self.log_lock:
            self.events = ([{'at': time.time(), 'summary': summary}] + self.events)[:45]

    def cameras(self):
        try:
            res = json.loads(zlm('getMediaList', self.secret, schema='rtsp', app='vision'))
            if res.get('code') != 0:
                raise ValueError('ZLM 拒绝查询机位')
            live = {entry['stream'] for entry in res.get('data', []) or []}
        except (ValueError, OSError):
            live = set()
            self.event('ZLM 状态暂不可用')
            stale = True
        else:
            stale = False
        return [{'id': k, 'name': v[0], 'zone': v[1], 'floor': '1F', 'x': LOC[k][0],
                 'y': LOC[k][1], 'online': self.streams[k] in live, 'unknown': stale}
                for k, v in SOURCES.items()]

    def status(self):
        with closing(self.connect()) as db:
            indexed = db.execute('SELECT COUNT(*),MIN(begin),MAX(end) FROM history').fetchone()
        return self.state() | {'cameras': self.cameras(), 'retention': RETENTION,
            'archiveCount': indexed[0], 'archiveStart': indexed[1], 'archiveEnd': indexed[2],
            'events': self.events}

    def source(self, camera):
        """The recorder runs independently of search jobs and indexes finalized segments only."""
        with TemporaryDirectory(prefix='vision-') as folder:
            folder = Path(folder)
            demo = folder / 'fixture.mp4'
            frames = [18+i%12 for i in range(FPS*8)]
            raw = b''.join(scene(camera, i).tobytes() for i in frames)
            subprocess.run(ffmpeg('-f', 'rawvideo', '-pix_fmt', 'rgb24', '-video_size', f'{SIZE}x{SIZE}',
                                  '-framerate', FPS, '-i', 'pipe:0', '-c:v', 'libx264', '-threads', 1,
                                  '-g', FPS, '-pix_fmt', 'yuv420p', '-preset', 'ultrafast', demo),
                           input=raw, capture_output=True, check=True, timeout=20)
            name = self.streams[camera]
            while not self.shutdown.is_set():
                if not self.state()['enabled'] or os.getenv('VOG_VISION_SKIP_SOURCE') == camera:
                    self.shutdown.wait(.8)
                    continue
                push = None
                recorder = None
                try:
                    push = subprocess.Popen(ffmpeg('-re', '-stream_loop', '-1', '-i', demo,
                                                   '-c:v', 'copy', '-f', 'flv',
                                                   f'rtmp://127.0.0.1:11935/vision/{name}'),
                                            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                            stderr=subprocess.DEVNULL)
                    time.sleep(1)
                    recorder = subprocess.Popen(ffmpeg('-rtsp_transport', 'tcp', '-timeout', 4500000, '-i',
                                  f'rtsp://127.0.0.1:18554/vision/{name}', '-map', '0:v:0', '-c:v', 'copy',
                                  '-f', 'segment', '-segment_time', SEGMENT_SECONDS, '-segment_atclocktime', 1,
                                  '-segment_list', 'pipe:1', '-segment_list_type', 'csv',
                                  '-reset_timestamps', 1, '-strftime', 1,
                                  '-segment_format_options', 'movflags=+faststart', folder / '%s.mp4'),
                                  stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
                    for file_name, p0, p1 in csv.reader(recorder.stdout):
                        path = folder / Path(file_name).name
                        if re.fullmatch(r'\d+\.mp4', path.name):
                            try:
                                length = float(p1)-float(p0)
                                payload = path.read_bytes()
                                if length > 0 and 1000 < len(payload) <= MAX_BYTES:
                                    identifier = uuid4().hex + '.mp4'
                                    evidence('PUT', self.token, identifier, payload)
                                    begin = float(path.stem)
                                    with closing(self.connect()) as db, db:
                                        db.execute('INSERT INTO history VALUES (?,?,?,?,?)',
                                                   (identifier, camera, begin, begin+length,time.time()))
                            except (OSError, ValueError):
                                self.event(f'{SOURCES[camera][0]}：录像段写入失败')
                            finally:
                                path.unlink(missing_ok=True)
                        if not self.state()['enabled'] or self.shutdown.is_set():
                            break
                except (OSError, ValueError):
                    self.event(f'{SOURCES[camera][0]}：录制连接失败，等待重连')
                finally:
                    for proc in (recorder, push):
                        if proc is not None and proc.poll() is None:
                            proc.terminate()
                            try:
                                proc.wait(timeout=2)
                            except subprocess.TimeoutExpired:
                                proc.kill()
                                proc.wait()
                    for path in folder.glob('[0-9]*.mp4'):
                        path.unlink(missing_ok=True)
                self.shutdown.wait(1.5)

    def retention(self):
        while not self.shutdown.wait(30):
            cutoff = time.time() - RETENTION
            try:
                if self.face_route is not None:
                    self.face_route.cleanup()
                with closing(self.connect()) as db, db:
                    ids = [(row['id'], 'history') for row in db.execute('SELECT id FROM history WHERE end<?', (cutoff,))]
                    ids += [(row['id'], 'search_photo') for row in db.execute('SELECT id FROM search_photo WHERE created<?', (cutoff,))]
                    db.execute("DELETE FROM search_job WHERE created<? AND state NOT IN ('queued','running')", (cutoff,))
                    db.execute("DELETE FROM recognition_event WHERE at<?", (cutoff,))
                for identifier, table in ids:
                    evidence('DELETE', self.token, identifier)
                    with closing(self.connect()) as db, db:
                        db.execute(f'DELETE FROM {table} WHERE id=?', (identifier,))
            except (OSError, sqlite3.Error):
                self.event('证据清理失败，下轮重试')

    def create(self, mode, body):
        if not self.state()['enabled']:
            raise ValueError('请先在插件管理启用分析插件')
        role = character(body.get('role'))
        begin = end = None
        if mode == 'offline':
            begin, end = window(body.get('begin'), body.get('end'))
            if end > time.time()+1:
                raise ValueError('结束时间不能晚于当前时间')
        with self.guard, closing(self.connect()) as db, db:
            n = db.execute("SELECT COUNT(*) FROM search_job WHERE mode=? AND state IN ('queued','running')", (mode,)).fetchone()[0]
            if n >= (1 if mode == 'online' else 5):
                raise ValueError('任务队列已满，请稍后重试')
            identifier = uuid4().hex
            db.execute('INSERT INTO search_job(id,mode,role,state,created,begin,end) VALUES(?,?,?,?,?,?,?)',
                       (identifier, mode, role, 'queued', time.time(), begin, end))
        self.event(f'创建{"在线" if mode == "online" else "离线"}检索 · {CHARACTERS[role][0]}')
        return {'id': identifier}

    def tasks(self, mode, identifier=None):
        with closing(self.connect()) as db:
            def get(row):
                if row is None:
                    return None
                return dict(row) | {'rows': json.loads(row['rows']), 'gaps': json.loads(row['gaps'])}
            if identifier:
                return get(db.execute('SELECT * FROM search_job WHERE mode=? AND id=?', (mode, identifier)).fetchone())
            return [get(row) for row in db.execute('SELECT * FROM search_job WHERE mode=? ORDER BY created DESC LIMIT 40', (mode,))]

    def progress(self, identifier, **changes):
        values = [json.dumps(v, ensure_ascii=False) if isinstance(v, list) else v for v in changes.values()]
        with closing(self.connect()) as db, db:
            db.execute('UPDATE search_job SET ' + ','.join(f'{k}=?' for k in changes) + ' WHERE id=?',
                       (*values, identifier))

    def record_event(self, job, source, verdict, at, proof='', offset=0, score=None, box=None):
        with closing(self.connect()) as db, db:
            db.execute("""INSERT OR IGNORE INTO recognition_event
                (job,mode,source,role,verdict,at,evidence,offset,score,box,model)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)""", (job['id'],job['mode'],source,job['role'],
                verdict,at,proof,offset,score,json.dumps(box or []),self.plugin.version))

    def evidence_events(self, before):
        with closing(self.connect()) as db:
            return [dict(row) | {'box': json.loads(row['box'])} for row in db.execute(
                'SELECT * FROM recognition_event WHERE id<? ORDER BY id DESC LIMIT 100', (before,))]

    def consume(self, mode):
        while not self.shutdown.is_set():
            with closing(self.connect()) as db, db:
                job = db.execute("SELECT * FROM search_job WHERE state='queued' AND mode=? ORDER BY created LIMIT 1",
                                 (mode,)).fetchone()
                if job:
                    db.execute("UPDATE search_job SET state='running' WHERE id=?", (job['id'],))
            if not job:
                self.shutdown.wait(.25)
                continue
            try:
                if mode == 'online':
                    self.online(job)
                else:
                    self.offline(job)
                self.event(f'{"在线" if mode == "online" else "离线"}检索完成 · {CHARACTERS[job["role"]][0]}')
            except Exception:
                LOG.exception('Synthetic search job failed')
                self.progress(job['id'], state='failed', error='检索失败，请查看插件日志')

    def snap(self, camera, target):
        from PIL import Image
        key = camera['id']
        began = time.time()
        try:
            payload = zlm('getSnap', self.secret, url=f'rtsp://127.0.0.1:18554/vision/{self.streams[key]}',
                          timeout_sec=9, expire_sec=0)
            captured = time.time()
            # ZLM may return an error placeholder even with status 200. This fixture is always 192x192.
            if not payload.startswith(b'\xff\xd8'):
                raise ValueError('ZLM 没有返回 JPEG')
            with Image.open(io.BytesIO(payload)) as img:
                if img.size != (SIZE, SIZE):
                    raise ValueError('无有效机位画面')
                match, = detect([img.convert('RGB')], target)
            identifier = uuid4().hex + '.jpg'
            evidence('PUT', self.token, identifier, payload)
            with closing(self.connect()) as db, db:
                db.execute('INSERT INTO search_photo VALUES (?,?)', (identifier, captured))
            return camera | {'state': 'hit' if match else 'miss', 'photo': identifier,
                             'at': captured, **(match or {})}
        except Exception:
            LOG.exception('Native ZLM screenshot failed for %s', key)
            return camera | {'state': 'failed', 'at': began, 'error': '抓拍、推理或证据写入失败'}

    def online(self, job):
        cameras = self.cameras()
        active = [c for c in cameras if c['online']]
        rows = {c['id']: c | {'state': 'scanning' if c['online'] else 'unavailable' if c['unknown'] else 'offline'}
                for c in cameras}
        self.progress(job['id'], planned=len(active), rows=list(rows.values()))
        failures = 0
        for camera in cameras:
            if not camera['online']:
                self.record_event(job, camera['id'], rows[camera['id']]['state'], job['created'])
        with ThreadPoolExecutor(max_workers=3) as pool:
            tasks = [pool.submit(self.snap, camera, job['role']) for camera in active]
            for done, task in enumerate(as_completed(tasks), 1):
                result = task.result()
                rows[result['id']] = result
                self.record_event(job, result['id'], result['state'], result['at'], result.get('photo',''),
                                  score=result.get('score'), box=result.get('box'))
                failures += result['state'] == 'failed'
                self.progress(job['id'], done=done, failed=failures, rows=list(rows.values()))
        self.progress(job['id'], state='partial' if failures else 'complete')

    def offline(self, job):
        a, b = job['begin'], job['end']
        with closing(self.connect()) as db:
            clips = [dict(r) for r in db.execute('SELECT * FROM history WHERE begin<? AND end>? AND indexed<=? ORDER BY begin,camera', (b, a, job['created']))]
        gaps = [{'camera': camera, 'begin': begin, 'end': end}
                for camera in SOURCES for begin, end in uncovered(a, b, [(c['begin'], c['end']) for c in clips if c['camera']==camera])
                if end-begin >= .5]
        self.progress(job['id'], planned=len(clips), gaps=gaps)
        if not clips:
            self.progress(job['id'], state='no_archive')
            return
        rows = []
        failures = 0
        for i, clip in enumerate(clips, 1):
            try:
                observed = archive_hits(evidence('GET', self.token, clip['id']), clip, a, b, job['role'])
                rows.extend(observed)
                if not observed:
                    self.record_event(job, clip['camera'], 'miss', max(a,clip['begin']), clip['id'],
                                      offset=max(0,a-clip['begin']))
                for hit in observed:
                    self.record_event(job, clip['camera'], 'hit', hit['at'], clip['id'], hit['offset'],
                                      hit['score'], hit['box'])
            except Exception:
                LOG.exception('Reading existing archive failed for %s', clip['camera'])
                self.record_event(job, clip['camera'], 'failed', max(a,clip['begin']), clip['id'])
                failures += 1
            self.progress(job['id'], done=i, failed=failures, rows=merge_hits(rows)[:500])
        self.progress(job['id'], state='partial' if failures or gaps else 'complete')


def api(app):
    class Search(handler(app)):
        def do_GET(self):
            path = urlsplit(self.path).path
            if path == '/workspace':
                return self.json(app.status())
            if app.face_route is not None:
                if path == '/face':
                    return self.json(app.face_route.index())
                if match := re.fullmatch(r'/face/([a-f0-9]{32})', path):
                    data = app.face_route.store.get(match.group(1))
                    return self.json(data if data else {'message':'演练不存在或已过期'},200 if data else 404)
            if path == '/events':
                from urllib.parse import parse_qs
                try:
                    before = int(parse_qs(urlsplit(self.path).query).get('before',['9223372036854775807'])[0])
                    if not 0 < before <= 9223372036854775807:
                        raise ValueError()
                    return self.json(app.evidence_events(before))
                except ValueError:
                    return self.json({'message':'事件游标无效'},400)
            if match := re.fullmatch(r'/(online|offline)(?:/([a-f0-9]{32}))?', path):
                data = app.tasks(*match.groups())
                return self.json(data if data is not None else {'message': '任务不存在'}, 200 if data is not None else 404)
            if path == '/status':
                return super().do_GET()
            return self.json({'message': '不存在'}, 404)

        def do_POST(self):
            if self.path in ('/task-fixture/onvif-person', '/task-fixture/onvif-lab-person'):
                return self.onvif_person_request()
            if self.path in ('/task-fixture/plan', '/task-fixture/inspect', '/task-fixture/provision', '/task-fixture/preview'):
                return self.fixture_request()
            if self.path == '/setting':
                return super().do_POST()
            live = re.fullmatch(r'/face/([a-f0-9]{32})/live/(north|studio|west|plaza|east)', self.path)
            if (live or self.path in ('/face/prepare','/face/search')) and app.face_route is None:
                return self.json({'message':'人脸演练未启用'},404)
            if not live and self.path not in ('/online', '/offline','/face/prepare','/face/search'):
                return self.json({'message': '不存在'}, 404)
            try:
                length = int(self.headers.get('Content-Length', 0))
                if not 0 < length <= (65536 if live else 1024):
                    raise ValueError('请求无效')
                payload = json.loads(self.rfile.read(length))
                if not isinstance(payload, dict):
                    raise ValueError('请求无效')
                if live:
                    offer = payload.get('sdp')
                    if not isinstance(offer,str) or not offer.startswith('v=0') or len(offer)>32768:
                        raise ValueError('视频协商请求无效')
                    stream = app.face_route.preview.get(*live.groups())
                    if stream is None:
                        return self.json({'message':'机位直播未开启或已结束'},404)
                    request = Request(ZLM+'whep?'+urlencode({'app':'vision','stream':stream}),
                                      data=offer.encode(), method='POST',
                                      headers={'Content-Type':'application/sdp'})
                    with NET.open(request,timeout=6) as response:
                        answer=response.read(32769).decode()
                        if response.status!=201 or len(answer)>32768 or not answer.startswith('v=0'):
                            raise ValueError('媒体服务没有返回有效信令')
                    self.json({'sdp':answer})
                elif self.path == '/face/prepare':
                    self.json(app.face_route.preflight())
                elif self.path == '/face/search':
                    if set(payload) != {'subject'} or not isinstance(payload['subject'],str):
                        raise ValueError('只允许选择固定合成角色')
                    self.json(app.face_route.begin(payload['subject']),202)
                else:
                    self.json(app.create(self.path[1:], payload), 202)
            except ValueError as problem:
                self.json({'message': str(problem)}, 400)
            except Exception:
                LOG.exception('Worker request failed')
                self.json({'message':'插件或证据存储不可用'},503)
        def onvif_person_request(self):
            from person_frame import MAX_BYTES
            supplied = self.headers.get('X-Vision-Token', '')
            if not hmac.compare_digest(supplied.encode(), app.token.encode()):
                return self.json({'message': '无权访问'}, 403)
            try:
                size = int(self.headers.get('Content-Length', '0'))
                captured_at = self.headers.get('X-Captured-At', '')
                if not (0 < size <= MAX_BYTES and len(captured_at) <= 40
                        and self.headers.get('Content-Type') == 'image/jpeg'):
                    raise ValueError()
                jpeg = self.rfile.read(size)
                if len(jpeg) != size:
                    raise ValueError()
                if self.path == '/task-fixture/onvif-lab-person':
                    from onvif_lab_person import inspect_lab_person
                    return self.json(inspect_lab_person(app.onvif_person, jpeg, captured_at))
                data = app.onvif_person.inspect(jpeg, captured_at,
                                                lambda key, b: evidence('PUT', app.token, key, b))
                return self.json(data)
            except ValueError:
                return self.json({'message': 'ONVIF 抓图无效'}, 422)
            except Exception:
                return self.json({'message': 'ONVIF 人形分析或证据服务暂不可用'}, 503)

        def fixture_request(self):
            fixture = getattr(app, 'task_fixture', None)
            if fixture is None:
                return self.json({'message': '合成演练源未启用'}, 404)
            supplied = self.headers.get('X-Vision-Token', '')
            if not hmac.compare_digest(supplied.encode(), app.token.encode()):
                return self.json({'message': '无权访问'}, 403)
            from task_fixture import request_window
            try:
                size = int(self.headers.get('Content-Length', 0))
                if not 0 < size <= (65536 if self.path.endswith('/preview') else 1024):
                    raise ValueError()
                data = json.loads(self.rfile.read(size))
                if not isinstance(data, dict):
                    raise ValueError()
                if self.path == '/task-fixture/provision':
                    if data:
                        raise ValueError()
                    return self.json(fixture.provision(), 202)
                if self.path == '/task-fixture/preview':
                    unit, sdp = data.get('unitId'), data.get('sdp')
                    if (set(data) != {'unitId','sdp'} or not isinstance(unit, str)
                            or not re.fullmatch(r'task_fixture_[a-f0-9]{32}', unit)
                            or not isinstance(sdp, str) or not sdp.startswith('v=0') or len(sdp) > 32768):
                        raise ValueError()
                    stream = fixture.online_stream(unit)
                    if stream is None:
                        return self.json({'message': '机位直播已结束'}, 404)
                    request = Request(ZLM+'whep?'+urlencode({'app':'vision','stream':stream}),
                                      data=sdp.encode(), method='POST', headers={'Content-Type':'application/sdp'})
                    with NET.open(request,timeout=6) as response:
                        answer = response.read(32769).decode()
                        if response.status != 201 or len(answer) > 32768 or not answer.startswith('v=0'):
                            raise ValueError()
                    return self.json({'sdp':answer})
                interval = request_window(data)
                if self.path == '/task-fixture/plan':
                    if set(data) - {'begin', 'end'}:
                        raise ValueError()
                    return self.json({'units': fixture.units(interval)})
                unit = data.get('unitId')
                if (set(data) - {'begin', 'end', 'unitId', 'detector', 'subject'}
                        or not isinstance(unit, str) or not re.fullmatch(r'(task_fixture_)?[a-f0-9]{32}', unit)):
                    raise ValueError()
                samples = fixture.inspect(data.get('detector'), data.get('subject'), unit, interval)
                return self.json({'samples': samples})
            except ValueError:
                return self.json({'message': '合成演练请求或素材无效'}, 422)
            except Exception:
                LOG.exception('Fixture media operation failed')
                return self.json({'message': '合成演练媒体不可用'}, 503)
    return Search


if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO)
    token = os.environ['VOG_VISION_INTERNAL_TOKEN']
    secret = os.environ['VOG_ZLM_SECRET']
    if len(token) < 32 or len(secret) < 32:
        raise SystemExit('Vision and ZLM require independent secrets of at least 32 characters')
    app = Workspace(Path(os.getenv('VOG_VISION_DATA','/data')), token, secret)
    ThreadingHTTPServer(('127.0.0.1', 18889), api(app)).serve_forever()
