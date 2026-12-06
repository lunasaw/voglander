#!/usr/bin/env python3
"""Local-only strict RTSP camera probe. Never serves RTP or contacts an address outside the lab."""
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

def archive_packets(path):
    nals=[x for x in re.split(b"\0\0\0\1|\0\0\1",Path(path).read_bytes()) if x]
    assert nals and all(len(x)<1300 for x in nals), "Fixture only supports small complete NAL units"
    seq=1
    for instant in range(min(75, max(1, int(os.getenv("PROFILE_G_FRAMES", "12"))))):
        for i,nal in enumerate(nals):
            rtp=struct.pack("!BBHII",128,96|(128 if i==len(nals)-1 else 0),seq,instant*9000,123456)+nal
            seq+=1
            yield b"$\x00"+struct.pack("!H",len(rtp))+rtp
        time.sleep(.07)

class StrictArchive(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(16)
        closed=threading.Event()
        lock=threading.Lock()
        def send(data):
            with lock: self.wfile.write(data)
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
            print(json.dumps({"method":verb,"requireReplay":require,"exactUtcWindow":within,
                              "rangeKind":headers.get("range","").split("=")[0],
                              "utcWindow": window if within else None}),flush=True)
            rows=[f"CSeq: {headers['cseq']}"]
            body=b""
            status="200 OK"
            if verb=="OPTIONS":
                rows.append("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN")
            elif verb=="DESCRIBE":
                rows.extend(["Content-Type: application/sdp", "Content-Base: rtsp://127.0.0.1:38554/archive/"])
                body=("v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=Synthetic archive\r\n"
                      "t=0 0\r\na=control:*\r\na=range:clock=20260601T080000Z-20260601T081000Z\r\n"
                      "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:trackID=0\r\n").encode("ascii")
            elif verb=="SETUP":
                rows.extend(["Session: archive-probe", "Transport: RTP/AVP/TCP;unicast;interleaved=0-1"])
            elif verb=="PLAY":
                rows.append("Session: archive-probe")
                if not require or not within:
                    status="457 Invalid Range"
            elif verb!="TEARDOWN":
                status="405 Method Not Allowed"
            rows.append(f"Content-Length: {len(body)}")
            if verb=="TEARDOWN" or status.startswith("457"): closed.set()
            send(("RTSP/1.0 "+status+"\r\n"+"\r\n".join(rows)+"\r\n\r\n").encode("ascii")+body)
            if verb=="PLAY" and status=="200 OK" and FILES.get(window):
                threading.Thread(target=play,args=(FILES[window],),daemon=True).start()
            if closed.is_set():
                return

class Loopback(socketserver.TCPServer):
    allow_reuse_address=True

with Loopback(("127.0.0.1",38554),StrictArchive) as server:
    server.serve_forever()
