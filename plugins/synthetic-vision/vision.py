"""Private service for the bundled synthetic-only analysis plugin."""
from contextlib import closing
from datetime import datetime, timezone
from dataclasses import dataclass
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import logging
import os
from pathlib import Path
import re
import sqlite3
import subprocess
from threading import Lock, Thread
import time
from urllib.parse import parse_qs, urlsplit
from typing import Callable
from uuid import uuid4

from fixtures import CHARACTERS, FPS, FRAMES, SIZE, SOURCES, scene

ROOT = Path(__file__).absolute().parent
UUID = re.compile(r"[0-9a-f]{32}")
PLUGIN = "synthetic-yolo"
MAX_RUNS = 30
LOG = logging.getLogger(__name__)


def ffmpeg(*args):
    return ["ffmpeg", "-nostdin", "-loglevel", "error", "-y", *map(str, args)]


def analyze(clip):
    # Load only the locally bundled artifact, never a filename from a request.
    import numpy as np
    from ultralytics import YOLO
    model = YOLO(str(ROOT / "weights.pt"))
    native = subprocess.run(ffmpeg("-i", clip, "-vf", f"fps={FPS},scale={SIZE}:{SIZE}",
                                   "-f", "rawvideo", "-pix_fmt", "rgb24", "-threads", 1, "pipe:1"),
                            capture_output=True, check=True, timeout=20).stdout
    size = SIZE * SIZE * 3
    frames = [np.frombuffer(native[i:i+size], np.uint8).reshape(SIZE, SIZE, 3)[:, :, ::-1].copy()
              for i in range(0, len(native), size)]
    if len(frames) < FPS * 5:
        raise RuntimeError("视频未完整接入")
    found = {}
    streaks = {}
    for i, result in enumerate(model.predict(frames, imgsz=SIZE, conf=.50, verbose=False, device="cpu")):
        hits = {list(CHARACTERS)[int(box.cls.item())]: round(float(box.conf.item()), 3)
                for box in result.boxes}
        for key in CHARACTERS:
            if key not in hits:
                streaks.pop(key, None)
                continue
            first, last, conf = streaks.get(key, (i, i, 0))
            streaks[key] = (first, i, max(conf, hits[key]))
            if i > first:
                current = found.get(key)
                found[key] = (current[0] if current else first, i, max(conf, current[2] if current else 0,
                                                                       hits[key]))
    return [(key, a/FPS, b/FPS, score) for key, (a, b, score) in found.items()]


def capture(source, identifier, output):
    """Push a local robot fixture, then pull it back from the fixed ZLM loopback via RTSP."""
    raw = b"".join(scene(source, i).tobytes() for i in range(FRAMES))
    # The unguessable stream key exists only inside the private media namespace.
    name = f"vision_{identifier}"
    with subprocess.Popen(ffmpeg("-re", "-f", "rawvideo", "-pix_fmt", "rgb24", "-video_size",
                                 f"{SIZE}x{SIZE}", "-framerate", FPS, "-i", "pipe:0", "-c:v", "libx264",
                                 "-threads", 1, "-g", FPS, "-pix_fmt", "yuv420p", "-preset", "ultrafast",
                                 "-tune", "zerolatency", "-f", "flv", f"rtmp://127.0.0.1:11935/vision/{name}"),
                          stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as push:
        def feed():
            try:
                push.communicate(input=raw, timeout=20)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                push.kill()
                push.wait()
        feeder = Thread(target=feed, daemon=True)
        feeder.start()
        try:
            for _ in range(15):
                try:
                    subprocess.run(ffmpeg("-rtsp_transport", "tcp", "-timeout", 2_500_000, "-i",
                                          f"rtsp://127.0.0.1:18554/vision/{name}", "-map", "0:v:0",
                                          "-c:v", "copy", "-t", 8, "-movflags", "+faststart", output),
                                   check=True, capture_output=True, timeout=16)
                    if output.stat().st_size > 1000:
                        return
                except (subprocess.CalledProcessError, subprocess.TimeoutExpired, FileNotFoundError):
                    if push.poll() is not None:
                        break
                time.sleep(.2)
            raise RuntimeError("ZLM 未能完成模拟流的录制")
        finally:
            if push.poll() is None:
                push.terminate()
            feeder.join(3)
            if push.poll() is None:
                push.kill()


@dataclass(frozen=True)
class AnalysisPlugin:
    id: str
    version: str
    artifact: Path
    capture: Callable
    infer: Callable

    @property
    def ready(self):
        return self.artifact.is_file()


# Built-ins are reviewed and bundled. HTTP requests cannot install or replace code.
PLUGINS = {PLUGIN: AnalysisPlugin(PLUGIN, "1.0.0", ROOT / "weights.pt", capture, analyze)}


class Club:
    def __init__(self, directory, plugin=PLUGINS[PLUGIN]):
        self.plugin = plugin
        self.root = directory
        directory.mkdir(parents=True, exist_ok=True)
        self.db = directory / "vision.sqlite"
        self.guard = Lock()
        with closing(self.connect()) as db, db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS settings(id INTEGER PRIMARY KEY, enabled INTEGER NOT NULL);
                INSERT OR IGNORE INTO settings VALUES(1,0);
                CREATE TABLE IF NOT EXISTS run(id TEXT PRIMARY KEY, source TEXT NOT NULL,
                    state TEXT NOT NULL, created TEXT NOT NULL, error TEXT NOT NULL DEFAULT '');
                CREATE TABLE IF NOT EXISTS hit(run TEXT REFERENCES run(id) ON DELETE CASCADE,
                    character TEXT, begin REAL, end REAL, score REAL, PRIMARY KEY(run, character));
                UPDATE run SET state='failed', error='服务重启中断' WHERE state IN ('capturing','analyzing');
                """)
        self.prune()

    def connect(self):
        db = sqlite3.connect(self.db, timeout=4)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        return db

    def prune(self):
        # Only one job runs at a time. Remove finalized/temporary files no longer indexed.
        with closing(self.connect()) as db, db:
            db.execute("DELETE FROM run WHERE id IN (SELECT id FROM run ORDER BY created DESC LIMIT -1 OFFSET ?)",
                       (MAX_RUNS,))
            keep = {r["id"] for r in db.execute("SELECT id FROM run WHERE state != 'failed'")}
        for path in self.root.glob("*.mp4"):
            if UUID.fullmatch(path.stem) and path.stem not in keep:
                path.unlink(missing_ok=True)

    def state(self):
        with closing(self.connect()) as db:
            runs = [dict(r) for r in db.execute("SELECT * FROM run ORDER BY created DESC LIMIT 10")]
            enabled = bool(db.execute("SELECT enabled FROM settings WHERE id=1").fetchone()[0])
        return {"id": self.plugin.id, "enabled": enabled, "ready": self.plugin.ready,
                "version": self.plugin.version, "runs": runs,
                "sources": [{"id": k, "name": v[0], "zone": v[1]} for k, v in SOURCES.items()],
                "characters": [{"id": k, "name": v[0], "color": v[1]} for k, v in CHARACTERS.items()]}

    def toggle(self, enabled):
        if type(enabled) is not bool:
            raise ValueError("需要布尔值")
        with self.guard, closing(self.connect()) as db, db:
            if not enabled and db.execute("SELECT 1 FROM run WHERE state IN ('capturing','analyzing')").fetchone():
                raise ValueError("等当前任务完成后再停用插件")
            db.execute("UPDATE settings SET enabled=? WHERE id=1", (enabled,))

    def start(self, source):
        if source not in SOURCES:
            raise ValueError("仅支持内置合成源")
        with self.guard, closing(self.connect()) as db, db:
            if not db.execute("SELECT enabled FROM settings WHERE id=1").fetchone()[0]:
                raise ValueError("请先启用插件")
            if db.execute("SELECT 1 FROM run WHERE state IN ('capturing','analyzing')").fetchone():
                raise ValueError("已有分析任务运行中")
            if not self.plugin.ready:
                raise ValueError("未找到内置模型")
            key = uuid4().hex
            now = datetime.now(timezone.utc).isoformat()
            db.execute("INSERT INTO run (id,source,state,created) VALUES (?,?,'capturing',?)", (key, source, now))
        Thread(target=self.run, args=(key, source), daemon=True).start()
        return {"id": key}

    def run(self, key, source):
        path = self.root / f"{key}.mp4"
        try:
            self.plugin.capture(source, key, path)
            with closing(self.connect()) as db, db:
                db.execute("UPDATE run SET state='analyzing' WHERE id=?", (key,))
            detections = self.plugin.infer(path)
            with closing(self.connect()) as db, db:
                db.executemany("INSERT INTO hit VALUES(?,?,?,?,?)", [(key, *hit) for hit in detections])
                db.execute("UPDATE run SET state='complete' WHERE id=?", (key,))
        except Exception:
            LOG.exception("Analysis job failed")
            path.unlink(missing_ok=True)
            with closing(self.connect()) as db, db:
                db.execute("UPDATE run SET state='failed',error='采集或推理失败，请检查媒体与插件日志' WHERE id=?", (key,))
        finally:
            with self.guard:
                self.prune()

    def search(self, term):
        match = term.strip().lower()
        if match not in CHARACTERS:
            match = next((k for k, v in CHARACTERS.items() if v[0] == match), "")
        if not match:
            raise ValueError("请选择或输入内置合成角色")
        with closing(self.connect()) as db:
            rows = db.execute("""SELECT run.id, source, created, character, begin, end, score FROM hit
                               JOIN run ON run.id=hit.run WHERE character=? AND state='complete'
                               ORDER BY created DESC LIMIT 30""", (match,)).fetchall()
        return [dict(r) | {"name": CHARACTERS[match][0], "zone": SOURCES[r["source"]][1]} for r in rows]

    def media(self, key):
        if not UUID.fullmatch(key):
            return None
        with closing(self.connect()) as db:
            record = db.execute("SELECT state FROM run WHERE id=?", (key,)).fetchone()
        path = self.root / f"{key}.mp4"
        return path if record and record["state"] == "complete" and path.is_file() else None


def handler(app):
    class Api(BaseHTTPRequestHandler):
        def json(self, data, status=200):
            encoded = json.dumps(data, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(encoded)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(encoded)

        def do_GET(self):
            url = urlsplit(self.path)
            try:
                if url.path == "/status":
                    self.json(app.state())
                elif url.path == "/results":
                    self.json(app.search(parse_qs(url.query).get("q", [""])[0]))
                elif url.path.startswith("/media/"):
                    path = app.media(url.path.removeprefix("/media/"))
                    if path is None:
                        self.json({"message": "录像不存在"}, 404)
                        return
                    try:
                        with path.open("rb") as f:
                            self.send_response(HTTPStatus.OK)
                            self.send_header("Content-Type", "video/mp4")
                            self.send_header("Cache-Control", "no-store")
                            self.send_header("Content-Length", str(os.fstat(f.fileno()).st_size))
                            self.end_headers()
                            while chunk := f.read(65536):
                                self.wfile.write(chunk)
                    except FileNotFoundError:
                        self.json({"message": "录像已过期"}, 404)
                else:
                    self.json({"message": "不存在"}, 404)
            except ValueError as error:
                self.json({"message": str(error)}, 400)

        def do_POST(self):
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 1024:
                    raise ValueError("请求无效")
                body = json.loads(self.rfile.read(length))
                if self.path == "/setting" and isinstance(body, dict) and body.keys() == {"enabled"}:
                    app.toggle(body["enabled"])
                    self.json(app.state())
                elif self.path == "/run" and isinstance(body, dict) and body.keys() == {"source"} and isinstance(body["source"], str):
                    self.json(app.start(body["source"]), 202)
                else:
                    self.json({"message": "不支持此操作"}, 400)
            except ValueError as error:
                self.json({"message": str(error)}, 400)
    return Api


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    club = Club(Path(os.getenv("VOG_VISION_DATA", "/data")))
    ThreadingHTTPServer(("127.0.0.1", 18889), handler(club)).serve_forever()
