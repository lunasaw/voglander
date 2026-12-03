"""Opt-in, closed-roster face matching for two internally generated streams."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from threading import Lock, Thread
from tempfile import TemporaryDirectory
from uuid import uuid4
import hashlib
import json
import logging
import os
import sqlite3
import subprocess
import time

from vision import ROOT, UUID, ffmpeg

LOG = logging.getLogger(__name__)
ACTORS = {"amber": "橙衣角色 A", "navy": "蓝衣角色 B"}
CAMERAS = ("north", "studio")
INTERVAL = 5
LOCKED_INTERVAL = 1
SECONDS = 37
WIDTH, HEIGHT = 640, 360
VERSION = "yunet-2023mar+sface-2021dec"
THRESHOLD = .48
MARGIN = .08

SCHEMA = """
CREATE TABLE IF NOT EXISTS face_subject (
    id TEXT PRIMARY KEY, label TEXT NOT NULL, feature BLOB NOT NULL, reference TEXT NOT NULL,
    model TEXT NOT NULL, enrolled_at REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS face_run (
    id TEXT PRIMARY KEY, subject TEXT NOT NULL, status TEXT NOT NULL, created REAL NOT NULL,
    finished REAL, error TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS face_event (
    id INTEGER PRIMARY KEY AUTOINCREMENT, run_id TEXT NOT NULL REFERENCES face_run(id) ON DELETE CASCADE,
    elapsed INTEGER NOT NULL, at REAL NOT NULL, camera TEXT, kind TEXT NOT NULL,
    evidence TEXT, box TEXT, score REAL, model TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS face_event_run ON face_event(run_id, id);
CREATE TABLE IF NOT EXISTS face_recording (
    run_id TEXT NOT NULL REFERENCES face_run(id) ON DELETE CASCADE,
    camera TEXT NOT NULL, evidence TEXT NOT NULL, PRIMARY KEY(run_id,camera)
);
CREATE TABLE IF NOT EXISTS face_proof (id TEXT PRIMARY KEY, run_id TEXT NOT NULL, created REAL NOT NULL);
"""


def advance(camera, misses, verdicts, seen=False):
    """Only good nonmatching observations count toward loss. Blind gaps have no camera."""
    hits = [key for key, val in verdicts.items() if val == "match"]
    if len(hits) > 1:
        return camera, misses, "uncertain"
    if hits:
        new = hits[0]
        if new == camera:
            return new, 0, "confirmed"
        return new, 0, "reacquired" if seen else "locked"
    if "failed" in verdicts.values():
        return camera, misses, "unavailable"
    if camera and camera in verdicts:
        misses += 1
        if misses >= 2:
            return None, 0, "lost"
    return camera, misses, None


class SampleCadence:
    def __init__(self):
        self.due = dict.fromkeys(CAMERAS, 3)
        self.locked = None

    def next(self):
        at = min(self.due.values())
        return at, tuple(camera for camera in CAMERAS if self.due[camera] == at)

    def advance(self, at, sampled, locked):
        for camera in sampled:
            self.due[camera] = at + (LOCKED_INTERVAL if camera == locked else INTERVAL)
        if self.locked != locked:
            if self.locked is not None:
                self.due[self.locked] = at + INTERVAL
            if locked is not None:
                self.due[locked] = at + LOCKED_INTERVAL
        self.locked = locked


class FacePreview:
    def __init__(self):
        self.lock = Lock()
        self.active = {}

    def open(self, run, streams):
        with self.lock:
            self.active[run] = (streams.copy(), set())

    def seen(self, run, camera):
        with self.lock:
            if run in self.active:
                self.active[run][1].add(camera)

    def get(self, run, camera):
        with self.lock:
            session = self.active.get(run)
            return session[0].get(camera) if session and camera in session[1] else None

    def close(self, run):
        with self.lock:
            self.active.pop(run, None)


class FaceStore:
    def __init__(self, path):
        self.path = path
        self.lock = Lock()
        with self.db() as db, db:
            db.executescript(SCHEMA)
            db.execute("UPDATE face_run SET status='failed',error='服务重启，演练已中断' WHERE status='running'")

    def db(self):
        db = sqlite3.connect(self.path, timeout=5)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        return closing(db)

    def enroll(self, key, label, feature, reference, model):
        with self.db() as db, db:
            db.execute("INSERT OR REPLACE INTO face_subject VALUES(?,?,?,?,?,?)",
                       (key,label,feature,reference,model,time.time()))

    def roster(self):
        with self.db() as db:
            return [dict(r) for r in db.execute("SELECT id,label,reference,model,enrolled_at FROM face_subject ORDER BY id")]

    def template(self, key):
        with self.db() as db:
            return db.execute("SELECT feature FROM face_subject WHERE id=?", (key,)).fetchone()[0]

    def start(self, key):
        if key not in [r["id"] for r in self.roster()]:
            raise ValueError("只允许检索预登记的合成角色")
        identifier = uuid4().hex
        with self.lock, self.db() as db, db:
            if db.execute("SELECT 1 FROM face_run WHERE status='running'").fetchone():
                raise ValueError("已有演练任务运行")
            last = db.execute("SELECT COUNT(*) FROM face_run WHERE created > ?", (time.time()-60,)).fetchone()[0]
            if last >= 2:
                raise ValueError("短时间内请求过多")
            db.execute("INSERT INTO face_run(id,subject,status,created) VALUES(?,?,'running',?)",
                       (identifier,key,time.time()))
        return identifier

    def record(self, run, elapsed, at, camera, kind, proof, bbox, score, version):
        with self.db() as db, db:
            db.execute("""INSERT INTO face_event(run_id,elapsed,at,camera,kind,evidence,box,score,model)
                          VALUES(?,?,?,?,?,?,?,?,?)""",
                       (run,elapsed,at,camera,kind,proof,json.dumps(bbox),score,version))

    def finish(self, key, status, error=""):
        with self.db() as db, db:
            db.execute("UPDATE face_run SET status=?,finished=?,error=? WHERE id=?", (status,time.time(),error,key))

    def list(self):
        with self.db() as db:
            return [dict(r) for r in db.execute("SELECT * FROM face_run ORDER BY created DESC LIMIT 20")]

    def get(self, key):
        if not UUID.fullmatch(key):
            return None
        with self.db() as db:
            row = db.execute("SELECT * FROM face_run WHERE id=?", (key,)).fetchone()
            if row is None:
                return None
            events = [dict(r) | {"box": json.loads(r["box"])} for r in
                      db.execute("SELECT * FROM face_event WHERE run_id=? ORDER BY id", (key,))]
            recordings = dict(db.execute("SELECT camera,evidence FROM face_recording WHERE run_id=?", (key,)))
            return dict(row) | {"events": events, "recordings": recordings}

    def recording(self, run, camera, evidence):
        with self.db() as db, db:
            db.execute("INSERT INTO face_recording VALUES(?,?,?)", (run,camera,evidence))

    def attach(self, run, identifier):
        with self.db() as db, db:
            db.execute("INSERT OR IGNORE INTO face_proof VALUES(?,?,?)", (identifier, run, time.time()))

    def expired_proofs(self):
        with self.db() as db:
            return [row["id"] for row in db.execute("SELECT id FROM face_proof WHERE created < ? LIMIT 100", (time.time()-3600,))]

    def discard_proof(self, key):
        with self.db() as db, db:
            db.execute("DELETE FROM face_proof WHERE id=?", (key,))

    def expire(self):
        with self.db() as db, db:
            db.execute("DELETE FROM face_run WHERE created < ? AND status != 'running'", (time.time()-3600,))


class Matcher:
    def __init__(self, root):
        import cv2
        self.cv2 = cv2
        cv2.setNumThreads(1)
        self.detector = cv2.FaceDetectorYN.create(str(root/"yunet.onnx"),"", (320,320), .72, .30)
        self.rec = cv2.FaceRecognizerSF.create(str(root/"sface.onnx"), "")
        self.lock = Lock()

    def candidates(self, image):
        import numpy as np
        h, w = image.shape[:2]
        with self.lock:
            self.detector.setInputSize((w,h))
            _, rows = self.detector.detect(image)
            results = []
            for row in rows if rows is not None else []:
                x,y,a,b = map(float,row[:4])
                if min(a,b) < 28:
                    continue
                aligned = self.rec.alignCrop(image,row)
                feature = self.rec.feature(aligned).reshape(-1)
                length = np.linalg.norm(feature)
                if length <= 0:
                    continue
                results.append(([x/w, y/h, (x+a)/w, (y+b)/h], feature/length))
            return results

    def decode(self, photo):
        import numpy as np
        return self.cv2.imdecode(np.frombuffer(photo,np.uint8), self.cv2.IMREAD_COLOR)

    def compare(self, photo, reference, distractor):
        image = self.decode(photo)
        if image is None or image.shape[:2] != (HEIGHT,WIDTH):
            raise ValueError("拍摄尺寸或 JPEG 无效")
        detections = []
        for bbox, feature in self.candidates(image):
            score = float(feature @ reference)
            other = float(feature @ distractor)
            detections.append((bbox,score,other))
        if not detections:
            return "empty",None,None
        bbox,score,other = max(detections,key=lambda r:r[1])
        result = "match" if score>=THRESHOLD and score-other>=MARGIN else "different"
        return result,[round(min(1,max(0,n)),5) for n in bbox],round(score,4)


def frame_series(actors, camera, target):
    from PIL import Image, ImageDraw, ImageEnhance
    scene = Image.new("RGB",(WIDTH,HEIGHT), "#73828a" if camera=="north" else "#627273")
    draw = ImageDraw.Draw(scene)
    draw.rectangle((0,211,WIDTH,HEIGHT),fill="#474d51")
    draw.rectangle((0,0,WIDTH,211),fill="#a8a6a0" if camera=="north" else "#899e9a")
    for x in range(0,WIDTH,115):
        draw.line((x,0,x,210),fill="#697877",width=3)
    draw.rectangle((WIDTH-130,36,WIDTH-22,209),fill="#36464d",outline="#dce2e1",width=3)
    draw.line((0,287,WIDTH,287),fill="#b8b29f",width=3)
    draw.rectangle((16,14,192,44),fill="#223045")
    draw.text((26,23), "CAM A - NORTH" if camera=="north" else "CAM B - STUDIO",fill="#eef5fc")
    other = "navy" if target=="amber" else "amber"
    from math import sin
    for i in range(SECONDS*6):
        second=i/6
        canvas=scene.copy()
        actor = ((target if camera=="north" else other) if 0<=second<11 else
                   (target if camera=="studio" and 20<=second<36 else None))
        if actor:
            sprite=actors[actor]
            cropped_bottom=int(sprite.height*.82)
            sprite=sprite.crop((0,0,sprite.width,cropped_bottom))
            speed = (second if second<11 else second-20)/12
            height=306 + int(min(1,speed)*45)
            width=max(1,int(sprite.width*height/sprite.height))
            sprite=sprite.resize((width,height))
            if camera=="studio":
                # A second exposure and viewing angle; template pixels are not copied as an unchanged crop.
                alpha=sprite.getchannel("A")
                sprite=ImageEnhance.Brightness(sprite.convert("RGB")).enhance(.87+sin(second)*.04).convert("RGBA")
                sprite.putalpha(alpha)
                sprite=sprite.rotate(-4, resample=Image.Resampling.BICUBIC, expand=True)
                width=sprite.width
            x=int((85 if camera=="north" else 420)+(270 if camera=="north" else -245)*min(1,speed))
            y=33+int(sin(second*9)*3)
            canvas.paste(sprite,(int(x-width/2),y),sprite)
        d=ImageDraw.Draw(canvas)
        d.text((19,HEIGHT-18),f"SYNTHETIC FEED / {second:05.2f}s",fill="#eef5fc")
        yield canvas.tobytes()


def prepare_assets(path):
    from PIL import Image
    import numpy as np
    image=Image.open(path).convert("RGB")
    halves = {}
    for i,name in enumerate(ACTORS):
        crop=image.crop((i*image.width//2,0,(i+1)*image.width//2,image.height))
        c=np.asarray(crop).astype(np.float32)
        green=c[:,:,1]
        other=np.maximum(c[:,:,0],c[:,:,2])
        matte=np.clip((green-other-32)/45,0,1)*(green>115)
        rgb=c.copy()
        rgb[:,:,1]=np.where((matte>0) & (matte<.99),np.minimum(green,other+18),green)
        rgba=np.dstack((rgb,255*(1-matte))).astype('uint8')
        sprite=Image.fromarray(rgba,"RGBA")
        b=sprite.getchannel("A").point(lambda x: 255 if x>240 else 0).getbbox()
        if not b:
            raise ValueError("合成角色素材无法读取")
        halves[name]=sprite.crop(b)
    return halves


class FaceRoute:
    def __init__(self, root, assets, token, secret, evidence, zlm):
        self.root=root
        self.assets=assets
        self.store=FaceStore(root/"face-route.sqlite")
        self.evidence=evidence
        self.zlm=zlm
        self.token=token
        self.secret=secret
        self.preview=FacePreview()
        self.matcher=None
        self.mutex=Lock()

    def enabled(self):
        return all((self.assets/f).is_file() for f in ("actors.jpg","yunet.onnx","sface.onnx"))

    def index(self):
        return {"model": VERSION,"actors": self.store.roster(), "ready": self.enabled(), "period":INTERVAL, "lockedPeriod":LOCKED_INTERVAL,
                "runs":self.store.list()}

    def register(self, actors):
        import numpy as np
        cv=self.matcher.cv2
        digest=hashlib.sha256((self.assets/"actors.jpg").read_bytes()).hexdigest()[:12]
        model=VERSION+"/"+digest
        enrolled={entry["id"]:entry for entry in self.store.roster()}
        for key,sprite in actors.items():
            if enrolled.get(key,{}).get("model")==model:
                continue
            from PIL import Image
            bg=Image.new("RGB",sprite.size,"#adb5b8")
            bg.paste(sprite,(0,0),sprite)
            arr=np.asarray(bg)
            faces=self.matcher.candidates(cv.cvtColor(arr,cv.COLOR_RGB2BGR))
            if len(faces)!=1:
                raise ValueError("固定合成底图须能检测到且只能有一张脸")
            box,feature=faces[0]
            x,y,u,v=box
            h,w=arr.shape[:2]
            px=max(0,int(w*(x-(u-x)*.22)));py=max(0,int(h*(y-(v-y)*.28)))
            qx=min(w,int(w*(u+(u-x)*.22)));qy=min(h,int(h*(v+(v-y)*.28)))
            data=cv.cvtColor(arr[py:qy,px:qx],cv.COLOR_RGB2BGR)
            ok,jpeg=cv.imencode(".jpg",data)
            if not ok: raise RuntimeError("合成登记图编码失败")
            identifier=uuid4().hex+".jpg"
            self.evidence("PUT",self.token,identifier,bytes(jpeg))
            self.store.enroll(key,ACTORS[key],feature.astype("<f4").tobytes(),identifier,model)

    def preflight(self):
        if not self.enabled(): raise ValueError("需要安装固定的合成角色素材与模型")
        with self.mutex:
            if self.matcher is None: self.matcher=Matcher(self.assets)
            actors=prepare_assets(self.assets/"actors.jpg")
            self.register(actors)
        return self.index()

    def begin(self, subject):
        self.preflight()
        self.store.expire()
        run=self.store.start(subject)
        Thread(target=self.run,args=(run,subject),daemon=True).start()
        return {"id":run}

    def cleanup(self):
        self.store.expire()
        for key in self.store.expired_proofs():
            try:
                self.evidence("DELETE", self.token, key)
                self.store.discard_proof(key)
            except OSError:
                LOG.warning("Face fixture evidence expiration will retry")
                break

    def acquire(self, stream, subject, run):
        import numpy as np
        try:
            photo=self.zlm("getSnap",self.secret, url=f"rtsp://127.0.0.1:18554/vision/{stream}",
                           timeout_sec=4,expire_sec=0)
            if not photo.startswith(b"\xff\xd8"):
                raise ValueError("未返回 JPEG")
            ref=np.frombuffer(self.store.template(subject),"<f4")
            alt=np.frombuffer(self.store.template("navy" if subject=="amber" else "amber"),"<f4")
            verdict,box,score=self.matcher.compare(photo,ref,alt)
            proof=None
            if verdict=="match":
                proof=uuid4().hex+".jpg"
                self.store.attach(run,proof)
                self.evidence("PUT",self.token,proof,photo)
            return verdict,proof,box,score,time.time()
        except Exception:
            LOG.exception("Face fixture snapshot failed")
            return "failed",None,None,None,time.time()

    def run(self, run, subject):
        processes=[]
        try:
            actors=prepare_assets(self.assets/"actors.jpg")
            with TemporaryDirectory(prefix="face-route-") as temp:
                clips={}
                for camera in CAMERAS:
                    clips[camera]=Path(temp)/f"{camera}.mp4"
                    with subprocess.Popen(ffmpeg("-f","rawvideo","-pix_fmt","rgb24","-video_size",f"{WIDTH}x{HEIGHT}",
                          "-framerate",6,"-i","pipe:0","-c:v","libx264","-threads",1,"-preset","ultrafast","-g",6,
                          "-pix_fmt","yuv420p","-movflags","+faststart",clips[camera]),
                          stdin=subprocess.PIPE,stderr=subprocess.DEVNULL) as encoder:
                        try:
                            for frame in frame_series(actors,camera,subject):
                                encoder.stdin.write(frame)
                            encoder.stdin.close()
                            if encoder.wait(timeout=20)!=0: raise RuntimeError("Fixture encoding failed")
                        finally:
                            if encoder.poll() is None: encoder.kill()
                for camera, clip in clips.items():
                    key=uuid4().hex+".mp4"
                    try:
                        self.store.attach(run,key)
                        self.evidence("PUT",self.token,key,clip.read_bytes())
                        self.store.recording(run,camera,key)
                    except Exception:
                        LOG.exception("Fixture recording unavailable; continuing live observations")
                names={camera:f"face_{camera}_{uuid4().hex}" for camera in CAMERAS}
                self.preview.open(run,names)
                origin=time.monotonic()
                for camera in CAMERAS:
                    processes.append(subprocess.Popen(ffmpeg("-re","-i",clips[camera],"-c:v","copy","-f","flv",
                        f"rtmp://127.0.0.1:11935/vision/{names[camera]}"),stderr=subprocess.DEVNULL,
                        stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL))
                camera=None
                misses=0
                seen=False
                cadence=SampleCadence()
                with ThreadPoolExecutor(max_workers=2) as pool:
                    while True:
                        at,sampled=cadence.next()
                        if at >= SECONDS-2:
                            break
                        remain=origin+at-time.monotonic()
                        if remain>0: time.sleep(remain)
                        observations=dict(zip(sampled,pool.map(lambda key:self.acquire(names[key],subject,run),sampled)))
                        verdicts={key:val[0] for key,val in observations.items()}
                        for key,(decision,proof,box,score,wall) in observations.items():
                            if proof:
                                self.preview.seen(run,key)
                            self.store.record(run,at,wall,key,decision,proof,box,score,VERSION)
                        camera,misses,event=advance(camera,misses,verdicts,seen)
                        cadence.advance(at,sampled,camera)
                        if event and event!="confirmed":
                            proof=box=score=where=None
                            wall=max(r[4] for r in observations.values())
                            if event in ("locked","reacquired"):
                                _,proof,box,score,wall=observations[camera]
                                where=camera
                                seen=True
                            self.store.record(run,at,wall,where,event,proof,box,score,VERSION)
            self.store.finish(run,"complete")
        except Exception:
            LOG.exception("Synthetic face route failed")
            self.store.finish(run,"failed","合成演练未完成，请查看插件运行日志")
        finally:
            self.preview.close(run)
            for process in processes:
                if process.poll() is None:
                    process.terminate()
                    try: process.wait(timeout=2)
                    except subprocess.TimeoutExpired: process.kill();process.wait()
