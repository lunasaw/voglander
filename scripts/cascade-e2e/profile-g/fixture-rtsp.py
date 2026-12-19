#!/usr/bin/env python3
"""Loopback-only synthetic Profile G camera. All media is interleaved in the current RTSP socket."""
from datetime import datetime, timedelta
import itertools
import json
import os
from pathlib import Path
import re
import socketserver
import struct
import threading
import time

WINDOW_A="clock=20260601T080100Z-20260601T080105Z"
WINDOW_B="clock=20260601T080600Z-20260601T080605Z"
WINDOW_SEEK="clock=20260601T080102Z-20260601T080105Z"
FILES={WINDOW_A: os.getenv("PROFILE_G_CLIP_A"),WINDOW_B: os.getenv("PROFILE_G_CLIP_B"),
       WINDOW_SEEK: os.getenv("PROFILE_G_CLIP_SEEK")}

CONTROLS = os.getenv("PROFILE_G_CONTROLS") == "true"
CALLS = itertools.count(1)


def clip(path):
    nals=[x for x in re.split(b"\0\0\0\1|\0\0\1",Path(path).read_bytes()) if x]
    assert nals and all(len(x)<1300 for x in nals), "Fixture only supports small complete NAL units"
    return nals


def archive_packets(path):
    nals=clip(path)
    seq=1
    for instant in range(min(75, max(1, int(os.getenv("PROFILE_G_FRAMES", "12"))))):
        for i,nal in enumerate(nals):
            rtp=struct.pack("!BBHII",128,96|(128 if i==len(nals)-1 else 0),seq,instant*9000,123456)+nal
            seq+=1
            yield b"$\x00"+struct.pack("!H",len(rtp))+rtp
        time.sleep(.07)

class ControlledPlayback:
    """Two time windows on one camera. Each accepted connection owns an independent playhead."""
    FORMAT = "%Y%m%dT%H%M%SZ"
    FIRST = datetime(2026, 6, 1, 8, 2)
    SECOND = datetime(2026, 6, 1, 8, 4)
    LENGTH = 60

    def __init__(self, send, lock, closed):
        self.number = next(CALLS)
        self.session = "recording-" + str(self.number)
        self.send, self.lock, self.closed = send, lock, closed
        self.start = None
        self.paused = False
        self.rate = 1.0
        self.position, self.end = 0, self.LENGTH
        self.clips = [clip(FILES[w]) for w in (WINDOW_A, WINDOW_SEEK, WINDOW_B)]
        self.sent = 0

    def frames(self):
        seq = 0
        try:
            while not self.closed.is_set():
                with self.lock:
                    delay = .1 / self.rate
                    if not self.paused and self.position < self.end:
                        color = 2 if self.start == self.SECOND else int(self.position >= 20)
                        nals = self.clips[color]
                        for i, nal in enumerate(nals):
                            seq += 1
                            payload = struct.pack("!BBHII", 128, 96 | (128 if i == len(nals)-1 else 0),
                                                  seq % 65536, self.sent * 9000, 123456) + nal
                            self.send(b"$\x00" + struct.pack("!H", len(payload)) + payload)
                        self.position += .1
                        self.sent += 1
                self.closed.wait(delay)
        except OSError:
            return

    def apply(self, method, headers, rows):
        rows.append("Session: " + self.session)
        if headers.get("session") != self.session:
            return "454 Session Not Found"
        if method == "PAUSE":
            self.paused = True
            return "200 OK"
        if method != "PLAY":
            return "200 OK"
        if headers.get("require") != "onvif-replay":
            return "551 Option Not Supported"
        first = self.start is None
        if not first and headers.get("immediate") != "yes":
            return "455 Method Not Valid in This State"
        if window := headers.get("range"):
            dates = re.fullmatch(r"clock=(\d{8}T\d{6}Z)-(\d{8}T\d{6}Z)", window)
            if not dates:
                return "457 Invalid Range"
            start, stop = (datetime.strptime(t, self.FORMAT) for t in dates.groups())
            if first:
                if start not in (self.FIRST, self.SECOND) or stop != start + timedelta(seconds=self.LENGTH):
                    return "457 Invalid Range"
                self.start = start
            if not self.start <= start < stop <= self.start + timedelta(seconds=self.LENGTH):
                return "457 Invalid Range"
            if not first and (start - self.start).total_seconds() == 19:
                rows.append("Range: " + window.replace("080219Z", "080218Z"))
                return "200 OK"
            self.position = (start - self.start).total_seconds()
            self.end = (stop - self.start).total_seconds()
            rows.append("Range: " + window)
        if self.start is None:
            return "457 Invalid Range"
        if "scale" in headers:
            speed = float(headers["scale"])
            # Deterministic device responses for rejection, missing capabilities,
            # delayed response and contradictory successful replies.
            if speed == 3:
                rows[0] = f"CSeq: {int(headers['cseq']) - 1}"
                rows.append("Scale: 3")
                return "200 OK"
            if speed == 4:
                return "455 Method Not Valid in This State"
            if speed == 5:
                return "551 Option Not Supported"
            if speed == 6:
                rows.append("Scale: 6")
                return "late"
            if speed == 7:
                rows.append("Scale: 1")
                return "200 OK"
            if speed == 8:
                rows[-1] = "Session: foreign-recording"
                rows.append("Scale: 8")
                return "200 OK"
            self.rate = speed
            rows.append("Scale: " + headers["scale"])
        self.paused = False
        if first:
            threading.Thread(target=self.frames, daemon=True).start()
        return "200 OK"


class StrictArchive(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(16)
        closed=threading.Event()
        lock=threading.RLock()
        def send(data):
            with lock: self.wfile.write(data)
        control = ControlledPlayback(send, lock, closed) if CONTROLS else None
        def play(path):
            try:
                for packet in archive_packets(path):
                    if closed.is_set(): return
                    send(packet)
            except (OSError, ValueError):
                return
        while True:
            try:
                first = self.rfile.read(1)
                if not first:
                    return
                if first == b"$":
                    header=self.rfile.read(3)
                    if len(header)!=3: return
                    size=struct.unpack("!H",header[1:])[0]
                    if len(self.rfile.read(size))!=size: return
                    continue
                line=first+self.rfile.readline(4096)
            except (TimeoutError, ConnectionResetError):
                return
            verb, _, _ = line.decode("ascii").strip().split(" ",2)
            headers={}
            while True:
                line=self.rfile.readline(4096)
                if not line or line==b"\r\n":
                    break
                k,v=line.decode("ascii").strip().split(":",1)
                headers[k.lower()]=v.strip()
            require="onvif-replay" in headers.get("require","").lower().split(",")
            window=headers.get("range","")
            within=bool(FILES.get(window))
            if not control:
                print(json.dumps({"method":verb,"requireReplay":require,"exactUtcWindow":within,
                              "rangeKind":headers.get("range","").split("=")[0],
                              "utcWindow": window if within else None}),flush=True)
            rows=[f"CSeq: {headers['cseq']}"]
            body=b""
            status="200 OK"
            if verb=="OPTIONS":
                rows.append("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN" + (", PAUSE" if control else ""))
            elif verb=="DESCRIBE":
                rows.extend(["Content-Type: application/sdp", "Content-Base: rtsp://127.0.0.1:38554/archive/"])
                body=("v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=Synthetic archive\r\n"
                      "t=0 0\r\na=control:*\r\na=range:clock=20260601T080000Z-20260601T081000Z\r\n"
                      "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:trackID=0\r\n").encode("ascii")
            elif verb=="SETUP":
                rows.extend(["Session: " + (control.session if control else "archive-probe"), "Transport: RTP/AVP/TCP;unicast;interleaved=0-1"])
            elif control and verb in ("PLAY", "PAUSE", "TEARDOWN"):
                with lock:
                    status = control.apply(verb, headers, rows)
                    if verb == "TEARDOWN":
                        closed.set()
                    print(json.dumps(dict(method=verb, session=control.number, sequence=int(headers["cseq"]),
                                          utcWindow=window, scale=headers.get("scale"), status=status,
                                          paused=control.paused, frames=control.sent)), flush=True)
                    late = status == "late"
                    head = "RTSP/1.0 " + ("200 OK" if late else status)
                    packet = ("\r\n".join([head, *rows, "Content-Length: 0", "", ""])).encode("ascii")
                    if late:
                        def delayed(data):
                            if not closed.wait(2.8):
                                send(data)
                        threading.Thread(target=delayed, args=(packet,), daemon=True).start()
                    else:
                        send(packet)
                if closed.is_set():
                    return
                continue
            elif verb=="PLAY":
                rows.append("Session: archive-probe")
                if not require or not within:
                    status="457 Invalid Range"
            elif verb!="TEARDOWN":
                status="405 Method Not Allowed"
            if control:
                print(json.dumps(dict(method=verb, session=control.number,
                                      sequence=int(headers["cseq"]), status=status)), flush=True)
            rows.append(f"Content-Length: {len(body)}")
            if verb=="TEARDOWN" or status.startswith("457"): closed.set()
            send(("RTSP/1.0 "+status+"\r\n"+"\r\n".join(rows)+"\r\n\r\n").encode("ascii")+body)
            if verb=="PLAY" and status=="200 OK" and FILES.get(window):
                threading.Thread(target=play,args=(FILES[window],),daemon=True).start()
            if closed.is_set():
                return

class Loopback(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address=True

with Loopback(("127.0.0.1",38554),StrictArchive) as server:
    server.serve_forever()
