#!/usr/bin/env python3
"""Run real FFmpeg -> ZLMediaKit -> ONVIF discovery/URI -> RTSP decoding on loopback."""
import argparse
import contextlib
import json
import secrets
import select
import socket
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent
HOST = "127.0.0.1"


def free_port():
    with socket.socket() as sock:
        sock.bind((HOST, 0))
        return sock.getsockname()[1]


def retries(effect, timeout=10):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        try:
            result = effect()
            if result:
                return result
        except (OSError, ValueError):
            pass
        time.sleep(.1)
    raise RuntimeError("Timed out waiting for the local media service")


@contextlib.contextmanager
def managed(*args, **kwargs):
    proc = subprocess.Popen(*args, **kwargs)
    try:
        yield proc
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=4)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=4)
        if proc.stdout is not None:
            proc.stdout.close()
        if proc.stderr is not None:
            proc.stderr.close()


def decode(ffmpeg, uri, width, height):
    result = subprocess.run(
        [ffmpeg, "-nostdin", "-v", "error", "-rtsp_transport", "tcp", "-i", uri,
         "-map", "0:v:0", "-frames:v", "12", "-f", "framecrc", "-"],
        capture_output=True, text=True, timeout=18, check=True,
    )
    frames = sum(line.startswith("0,") for line in result.stdout.splitlines())
    if frames != 12 or f"#dimensions 0: {width}x{height}" not in result.stdout:
        raise RuntimeError(f"Expected 12 real frames at {width}x{height} for the selected profile")
    return frames


def run(binary, ffmpeg):
    with tempfile.TemporaryDirectory(prefix="onvif-lab-") as tmp, contextlib.ExitStack() as stack:
        work = Path(tmp)
        http, rtsp, rtmp = (free_port() for _ in range(3))
        secret = secrets.token_hex(20)
        config = work / "config.ini"
        config.write_text(f"""[api]
secret={secret}
[general]
listen_ip={HOST}
[http]
port={http}
sslport=0
[rtsp]
port={rtsp}
sslport=0
[rtmp]
port={rtmp}
sslport=0
[rtc]
port=0
tcpPort=0
signalingPort=0
signalingSslPort=0
[rtp_proxy]
port=0
[shell]
port=0
[hook]
enable=0
[srt]
port=0
""", encoding="utf-8")
        stderr = stack.enter_context((work / "zlm.log").open("w", encoding="utf-8"))
        stack.enter_context(managed(
            [str(binary), "-c", str(config), "-t", "2", "--affinity=0", "--log-dir", str(work / "logs")],
            cwd=work, stdout=stderr, stderr=subprocess.STDOUT))

        def api(name, **query):
            params = urllib.parse.urlencode({"secret": secret, **query})
            request = urllib.request.Request(f"http://{HOST}:{http}/index/api/{name}?{params}")
            with urllib.request.urlopen(request, timeout=4) as reply:
                payload = json.load(reply)
            return payload if payload.get("code") == 0 else None

        version = retries(lambda: api("version"))
        for profile, size, fps in (("main", "640x360", "15"), ("sub", "320x180", "10")):
            stack.enter_context(managed(
                [ffmpeg, "-nostdin", "-v", "error", "-re", "-f", "lavfi", "-i",
                 f"testsrc2=size={size}:rate={fps}", "-c:v", "libx264", "-threads", "1",
                 "-g", fps, "-tune", "zerolatency", "-an", "-f", "flv", f"rtmp://{HOST}:{rtmp}/live/{profile}"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
        for profile in ("main", "sub"):
            retries(lambda: (api("getMediaList", schema="rtsp", app="live", stream=profile) or {}).get("data"))
        server = stack.enter_context(managed(
            [sys.executable, str(ROOT / "server.py"), "--main-rtsp", f"rtsp://{HOST}:{rtsp}/live/main",
             "--sub-rtsp", f"rtsp://{HOST}:{rtsp}/live/sub"],
            encoding="utf-8", stdout=subprocess.PIPE, stderr=subprocess.DEVNULL))
        if not select.select([server.stdout], [], [], 5)[0]:
            raise RuntimeError("ONVIF server did not emit ready")
        ready = json.loads(server.stdout.readline())

        def client(*args):
            return json.loads(subprocess.run(
                [sys.executable, str(ROOT / "client.py"), *args], capture_output=True, text=True,
                check=True, timeout=10).stdout)

        found = client("discover", "--port", str(ready["discovery"]["port"]), "--timeout", ".2")["devices"]
        if len(found) != 1 or found[0]["endpoint"] != ready["endpoint"]:
            raise RuntimeError("Discovered device does not match the virtual camera")
        profiles = client("inspect", "--endpoint", found[0]["endpoint"])["profiles"]
        if [profile["token"] for profile in profiles] != ["main", "sub"]:
            raise RuntimeError("Camera did not provide both main and sub profiles")
        for profile in profiles:
            profile["decodedFrames"] = decode(ffmpeg, profile["uri"], profile["width"], profile["height"])
            del profile["uri"]
        upstream = api("getStreamUrl", onvif_url=found[0]["endpoint"])
        if upstream is None or upstream.get("url") != f"rtsp://{HOST}:{rtsp}/live/main":
            raise RuntimeError("ZLMediaKit ONVIF resolver did not select the expected main profile")
        print(json.dumps({"zlmCommit": version.get("data", {}).get("commitHash"),
                          "unicastDiscovery": True, "independentClientProfiles": profiles,
                          "zlmUriResolverSelectedMain": True}, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zlm-bin", type=Path, required=True, help="ZLMediaKit MediaServer built with ONVIF resolver")
    parser.add_argument("--ffmpeg", default="ffmpeg", help="FFmpeg build with libx264 and RTMP+RTSP support")
    args = parser.parse_args()
    run(args.zlm_bin.resolve(strict=True), args.ffmpeg)


if __name__ == "__main__":
    main()
