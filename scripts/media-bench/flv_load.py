"""Loopback-only benchmark for authenticated Voglander FLV playback and archive I/O."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import selectors
import statistics
import struct
import subprocess
import threading
import time
from urllib.error import HTTPError
from urllib.parse import quote, urlencode
from urllib.request import ProxyHandler, Request, build_opener

APP = "/api/v1/onvif/devices"
BASE = "http://127.0.0.1:" + os.environ.get("BENCH_HTTP_PORT", "28181")
ZLM = "http://127.0.0.1:" + os.environ.get("BENCH_ZLM_PORT", "28082")
NODE = "zlm-product"
SECRET = os.environ.get("BENCH_ZLM_SECRET", "")
OPENER = build_opener(ProxyHandler({}))
WIDTH, HEIGHT = 320, 180
FRAME_BYTES = WIDTH * HEIGHT
TOKEN = ""


class Rejected(Exception):
    def __init__(self, status):
        self.status = status
        super().__init__(str(status))


def request(path, method="GET", body=None, *, root=BASE, authenticated=True):
    headers = {"Content-Type": "application/json"}
    if authenticated and TOKEN:
        headers["Authorization"] = "Bearer " + TOKEN
    req = Request(root + path, None if body is None else json.dumps(body).encode(), headers, method=method)
    try:
        with OPENER.open(req, timeout=20) as reply:
            return json.load(reply)
    except HTTPError as exc:
        exc.close()
        raise Rejected(exc.code) from None


def api(path, method="GET", body=None):
    result = request(path, method, body)
    if result.get("code") != 0:
        raise Rejected(result.get("code", 0))
    return result.get("data")


def zlm(operation, **args):
    reply = request(f"/index/api/{operation}?" + urlencode({"secret": SECRET, **args}), root=ZLM, authenticated=False)
    if reply["code"] != 0:
        raise Rejected(reply["code"])
    return reply


def eventually(fn, timeout=14):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            answer = fn()
            if answer:
                return answer
        except (Rejected, OSError):
            pass
        time.sleep(.20)
    raise RuntimeError("fixture did not reach the required state")


def ms(before):
    return round((time.monotonic() - before) * 1000, 1)


def decode(path, start, hold_seconds, stop_at=None, authenticated=True, on_first=None):
    if stop_at:
        # MP4 replay may require HTTP range seeking (e.g. an end-positioned moov atom).
        with subprocess.Popen(["ffmpeg", "-nostdin", "-loglevel", "error", "-threads", "1",
                               "-filter_threads", "1", "-rw_timeout", "8000000", "-i", BASE + path, "-map", "0:v",
                               "-an", "-pix_fmt", "gray", "-frames:v", str(stop_at), "-threads", "1",
                               "-f", "rawvideo", "pipe:1"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                              bufsize=0) as process:
            first = None
            read = 0
            deadline = time.monotonic() + 10
            try:
                # Avoid mixing buffered FileIO.read with communicate: a partial frame in
                # Python's internal buffer would otherwise look like a missing decoded frame.
                with selectors.DefaultSelector() as watch:
                    watch.register(process.stdout, selectors.EVENT_READ)
                    while read < FRAME_BYTES and time.monotonic() < deadline:
                        if not watch.select(max(0, deadline - time.monotonic())):
                            break
                        block = os.read(process.stdout.fileno(), FRAME_BYTES - read)
                        if not block:
                            break
                        read += len(block)
                    if read == FRAME_BYTES:
                        first = ms(start)
                tail, _ = process.communicate(timeout=7)
            finally:
                if process.poll() is None:
                    process.kill()
            frames = (read + len(tail)) // FRAME_BYTES
            return dict(first_frame_ms=first, decoded_frames=frames,
                        outcome="ok" if process.returncode == 0 and frames == stop_at else "no_frame")
    # Observe the HTTP status on the same request that feeds the real decoder. FFmpeg's
    # HTTP logging can collapse every 5xx into a generic "5XX" error on some versions.
    headers = {"Authorization": "Bearer " + TOKEN} if authenticated else {}
    try:
        reply = OPENER.open(Request(BASE + path, headers=headers), timeout=10)
    except HTTPError as exc:
        exc.close()
        return dict(first_frame_ms=None, decoded_frames=0, outcome=f"http_{exc.code}")
    with reply:
        if reply.headers.get_content_type() != "video/x-flv":
            # A 200 JSON error must never be fed to a decoder or scored as a successful admission.
            return dict(first_frame_ms=None, decoded_frames=0, outcome=f"http_{reply.status}_not_flv")
        return decoded_media(reply, start, hold_seconds, stop_at, on_first)


def decoded_media(reply, start, hold_seconds, stop_at, on_first):
    command = ["ffmpeg", "-nostdin", "-loglevel", "error", "-threads", "1", "-filter_threads", "1",
               "-analyzeduration", "500000", "-probesize", "32768", "-i", "pipe:0",
               "-map", "0:v:0", "-an", "-pix_fmt", "gray"]
    if stop_at:
        command += ["-frames:v", str(stop_at)]
    command += ["-threads", "1", "-f", "rawvideo", "pipe:1"]
    first = None
    byte_count = 0
    status = None
    deadline = time.monotonic() + 15
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as process:
        # Pipe only the media body. Closing FFmpeg terminates the feeder's next write.
        # read1 avoids waiting for a full network buffer on a live stream.
        def read_media():
            try:
                while payload := reply.read1(16384):
                    process.stdin.write(payload)
                    process.stdin.flush()
            except (OSError, ValueError):
                pass
            finally:
                try:
                    process.stdin.close()
                except OSError:
                    pass

        feeder = threading.Thread(target=read_media, daemon=True)
        feeder.start()
        try:
            with selectors.DefaultSelector() as watch:
                watch.register(process.stdout, selectors.EVENT_READ)
                while watch.get_map() and time.monotonic() < deadline:
                    for key, _ in watch.select(max(0, min(.2, deadline - time.monotonic()))):
                        buf = os.read(key.fd, 65536)
                        if not buf:
                            watch.unregister(key.fd)
                            continue
                        byte_count += len(buf)
                        if first is None and byte_count >= FRAME_BYTES:
                            first = ms(start)
                            if on_first is not None:
                                on_first()
                            deadline = time.monotonic() + hold_seconds
            if first is not None and not stop_at:
                # A live viewer must remain active long enough to overlap competing viewers.
                status = "ok" if byte_count // FRAME_BYTES >= max(5, hold_seconds * 7) else "underflow"
            if stop_at:
                status = "ok" if byte_count // FRAME_BYTES == stop_at else "underflow"
        finally:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            feeder.join(timeout=11)
            if feeder.is_alive():
                raise RuntimeError("media feeder exceeded its read timeout")
    if first is None:
        status = "no_frame"
    return dict(first_frame_ms=first, decoded_frames=byte_count // FRAME_BYTES, outcome=status)


def viewer(index, camera, gate, hold, stage_start, on_first):
    gate.wait(timeout=25)
    before = time.monotonic()
    detail = f"{APP}/{camera['id']}"
    preview = None
    try:
        preview = api(detail + "/preview", "POST", {"profile": camera["profile"]})
        provision_ms = ms(before)
        query = urlencode({k: preview[k] for k in ("node", "vhost", "app", "stream")})
        active_started = None
        def mark_first():
            nonlocal active_started
            active_started = ms(stage_start)
            on_first()
        decoded = decode("/api/v1/media-preview/flv?" + query, before, hold, on_first=mark_first)
        return dict(viewer=index, camera=camera["lane"], provision_ms=provision_ms,
                    active_started_ms=active_started, active_end_ms=ms(stage_start), **decoded)
    except Rejected as exc:
        return dict(viewer=index, camera=camera["lane"], outcome=f"preview_{exc.status}")
    except (OSError, ValueError):
        return dict(viewer=index, camera=camera["lane"], outcome="transport_error")
    finally:
        if preview:
            # A failed cleanup aborts acceptance, it must not be silently ignored.
            api(detail + "/preview/" + preview["stream"], "DELETE")


def capture(camera, seconds):
    path = f"{APP}/{camera['id']}/cloud-recording"
    profile = {"profile": camera["profile"]}
    started = time.monotonic()
    wall = int(time.time() * 1000) - 3000
    assert api(path + "/start", "POST", profile)["recording"]
    start_ms = ms(started)
    time.sleep(seconds)
    stopped = time.monotonic()
    assert not api(path + "/stop", "POST", profile)["recording"]
    stop_ms = ms(stopped)
    params = urlencode(profile | dict(**{"from": wall, "to": int(time.time() * 1000) + 3000}))
    clips = eventually(lambda: api(path + "/clips?" + params))
    return dict(clip=clips[-1], clip_count=len(clips), start_ms=start_ms, stop_ms=stop_ms)


def replay(camera, clip):
    start = time.monotonic()
    ticket = api(f"{APP}/{camera['id']}/cloud-recording/grant", "POST",
                 {"profile": camera["profile"], "key": clip["key"]})["ticket"]
    path = "/api/v1/cloud-recordings/file/" + quote(clip["key"], safe="") + "?" + urlencode({"ticket": ticket})
    return decode(path, start, 6, stop_at=30, authenticated=False)


TALK = "/api/v1/live/talk"
TALK_DEVICE = "34020000001320000091"
TALK_CHANNEL = "34020000001320000092"


def talk_events():
    events = []
    for row in Path(os.environ["GB_TALK_EVENTS"]).read_text().splitlines():
        try:
            event = json.loads(row)
            events.append(event)
        except json.JSONDecodeError:
            pass  # Writer may be between data and newline.
    return events


def talk_audio(path, send=None):
    req = Request(BASE + path, data=send, headers={"Authorization": "Bearer " + TOKEN,
                  "Content-Type": "application/octet-stream"}, method="POST" if send else "GET")
    with OPENER.open(req, timeout=5) as response:
        return response.status, response.read()


def duplex_talk():
    offset = len(talk_events())
    sent = 0
    reply = api(TALK, "POST", {"deviceId": TALK_DEVICE, "channelId": TALK_CHANNEL, "duplex": True})
    live = TALK + "/" + reply["id"]
    received = bytearray()
    try:
        eventually(lambda: api(live)["state"] == "ready", timeout=6)
        raw = struct.pack("<800h", *(int(8000 * math.sin(math.pi * n / 4)) for n in range(800)))
        for _ in range(8):
            status, _ = talk_audio(live + "/audio", raw)
            assert status == 204
            sent += 1
            time.sleep(.095)
            _, sample = talk_audio(live + "/audio")
            received += sample
        event = eventually(lambda: next((e for e in talk_events()[offset:] if e["event"] == "media"
                                      and e.get("tone_hz") == 1000 and e.get("rms", 0) > 500), None), timeout=4)
        assert any(e["event"] == "invite" and e.get("duplex") for e in talk_events()[offset:])
        values = struct.unpack(f"<{len(received)//2}h", received)
        total = min(len(values), 4000)
        assert total >= 1600, "return audio was not decoded"
        def power(hz):
            re = sum(values[i] * math.cos(2 * math.pi * hz * i / 8000) for i in range(total))
            im = sum(values[i] * math.sin(2 * math.pi * hz * i / 8000) for i in range(total))
            return re * re + im * im
        assert power(700) > 5 * max(power(500), power(1000), 1), "wrong return tone"
    finally:
        req = Request(BASE + live, headers={"Authorization": "Bearer " + TOKEN}, method="DELETE")
        with OPENER.open(req, timeout=5) as response:
            assert response.status == 204
    bye = eventually(lambda: next((e for e in talk_events()[offset:] if e["event"] == "bye"), None), timeout=4)
    return dict(device_received_hz=event["tone_hz"], controller_received_hz=700,
                uplink_chunks=sent, return_pcm_samples=len(received)//2, device_rtp_packets=bye["packets"], bye=True)


def stats(values):
    if not values:
        return None
    ordered = sorted(values)
    return {"min": ordered[0], "p50": statistics.median(ordered),
            "p95": ordered[math.ceil(.95 * len(ordered)) - 1], "max": ordered[-1]}


def sample_process(pid):
    status = {}
    for line in Path(f"/proc/{pid}/status").read_text().splitlines():
        key, _, value = line.partition(":")
        if key in ("VmRSS", "Threads"):
            status[key] = int(value.split()[0])
    jiffies = Path(f"/proc/{pid}/stat").read_text().rsplit(") ", 1)[1].split()
    return dict(rss_kib=status["VmRSS"], threads=status["Threads"], fds=len(os.listdir(f"/proc/{pid}/fd")),
                cpu_ticks=int(jiffies[11]) + int(jiffies[12]))


def resources():
    return {name: sample_process(os.environ[key]) for name, key in
            {"voglander": "BENCH_VOG_PID", "zlm": "BENCH_ZLM_PID", "redis": "BENCH_REDIS_PID"}.items()}


def stage(n, cameras, hold, archive=None):
    samples, commands = [], []
    done = threading.Event()

    def sampler():
        while not done.is_set():
            samples.append(resources())
            done.wait(.25)

    def probe():
        while not done.is_set():
            before = time.monotonic()
            try:
                api(APP)
            except (OSError, Rejected):
                commands.append(None)
            else:
                commands.append(ms(before))
            done.wait(.35)

    sampler_thread = threading.Thread(target=sampler)
    probe_thread = threading.Thread(target=probe)
    sampler_thread.start()
    probe_thread.start()
    start_gate = threading.Barrier(n + 1)
    stage_start = time.monotonic()
    ready = threading.Event()
    ready_count = 0
    ready_lock = threading.Lock()

    def on_frame():
        nonlocal ready_count
        with ready_lock:
            ready_count += 1
            if ready_count == min(n, 16):
                ready.set()

    def mixed_when_live(function, *args):
        if not ready.wait(timeout=18):
            raise RuntimeError("could not start mixed work while the expected live decoders are active")
        offset = ms(stage_start)
        result = function(*args)
        return result | dict(stage_started_ms=offset, stage_ended_ms=ms(stage_start))
    try:
        with ThreadPoolExecutor(n + 3) as pool:
            tasks = [pool.submit(viewer, i + 1, cameras[i % len(cameras)], start_gate, hold, stage_start, on_frame) for i in range(n)]
            start_gate.wait(timeout=25)
            if archive:
                recording = pool.submit(mixed_when_live, capture, cameras[1], 6)
                viewing = pool.submit(mixed_when_live, replay, cameras[0], archive)
                talk = pool.submit(mixed_when_live, duplex_talk)
            rows = [task.result() for task in tasks]
            mixed = None
            if archive:
                capture_result = recording.result()
                mixed = {"recording": {k: v for k, v in capture_result.items() if k != "clip"},
                         "prior_clip_playback": viewing.result(), "duplex_talk": talk.result(),
                         "new_clip_playback": replay(cameras[1], capture_result["clip"])}
    finally:
        done.set()
        sampler_thread.join()
        probe_thread.join()

    cleanup_started = time.monotonic()
    def no_preview():
        rows = zlm("getMediaList", app="onvif-preview").get("data") or []
        return len(rows) == 0
    eventually(no_preview)
    accepted = [r for r in rows if r["outcome"] == "ok"]
    measured = [r["first_frame_ms"] for r in accepted]
    edges = sorted([edge for r in accepted for edge in
                    ((r["active_started_ms"], 1), (r["active_end_ms"], -1))])
    peak = active = 0
    for _, delta in edges:
        active += delta
        peak = max(peak, active)

    resources_summary = {}
    for name in samples[0]:
        resource = {key: max(s[name][key] for s in samples) for key in ("rss_kib", "fds", "threads")}
        ticks = samples[-1][name]["cpu_ticks"] - samples[0][name]["cpu_ticks"]
        resource["cpu_user_system_seconds"] = round(ticks / os.sysconf("SC_CLK_TCK"), 3)
        resources_summary[name] = resource
    return {"attempted": n, "peak_simultaneously_decoding": peak, "mixed": mixed, "camera_count": len(cameras), "minimum_hold_seconds_after_first_frame": hold,
            "outcomes": dict(Counter(r["outcome"] for r in rows)), "ttff_ms": stats(measured),
            "control_probe": {"counts": len(commands), "failures": commands.count(None),
                              "latency_ms": stats([c for c in commands if c is not None])},
            "zlm_cleanup_ms": ms(cleanup_started), "resources_peak": resources_summary,
            "viewers": rows}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--levels", type=int, nargs="+", default=[1, 4, 8, 16, 24, 32, 16])
    parser.add_argument("--hold", type=int, default=8)
    parser.add_argument("--without-mixed", action="store_true")
    parser.add_argument("--rtc-levels", type=int, nargs="+", help="also run Chromium WebRTC stages")
    args = parser.parse_args()
    if not SECRET or any(not 1 <= n <= 32 for n in args.levels) or not 4 <= args.hold <= 60:
        parser.error("run in the provided fixture; levels must be 1–32, hold 4–60 seconds")
    global TOKEN
    run = Path(os.environ["BENCH_RUN"])
    TOKEN = api("/auth/login", "POST", {"username": "admin", "password": os.environ.get("LAB_PASSWORD", "admin123")})["accessToken"]
    api("/api/v1/mediaNode/insert", "POST", dict(
        serverId=NODE, name="Isolated media benchmark", host=ZLM, secret=SECRET,
        enabled=True, hookEnabled=True, weight=1))
    cameras = []
    for n in range(1, 5):
        addr = f"http://127.0.0.1:4809{n}/onvif/device_service"
        eventually(lambda: request("/index/api/isMediaOnline?" + urlencode(dict(
            secret=SECRET, schema="rtsp", vhost="__defaultVhost__", app="live",
            stream=f"media-bench-{n}")), root=ZLM, authenticated=False).get("online"))
        camera = api(APP, "POST", {"name": f"Concurrent fixture {n}", "node": NODE, "address": addr})
        info = api(f"{APP}/{camera['id']}/information", "POST", {"username": "", "password": ""})
        cameras.append({"id": camera["id"], "lane": n, "profile": info["profiles"][0]["token"]})
    reference = None
    if not args.without_mixed:
        eventually(lambda: any(e["event"] == "registered" for e in talk_events()))
        api("/api/v1/device-cmd/query-catalog", "POST", {"deviceId": TALK_DEVICE})
        duplex_talk()  # Confirm independent SIP and audio readiness before the mixed workload.
        reference = capture(cameras[0], 6)
        check = replay(cameras[0], reference["clip"])
        assert check["outcome"] == "ok", check
    result = {"started_utc": datetime.now(timezone.utc).isoformat(), "git_sha": os.environ["BENCH_GIT_SHA"],
              "software": {"ffmpeg": subprocess.check_output(["ffmpeg", "-version"], text=True).splitlines()[0],
                           "linux": os.uname().release, "logical_cpus": os.cpu_count()},
              "input": {"width": WIDTH, "height": HEIGHT, "fps": 15, "codec": "H.264", "gop_frames": 15,
                        "distinct_cameras": len(cameras), "audio": False, "http_proxy": True, "loopback": True},
              "baselines": resources(), "stages": []}
    for i, n in enumerate(args.levels):
        row = stage(n, cameras, args.hold, reference["clip"] if reference and i == len(args.levels) - 1 else None)
        result["stages"].append(row)
        (run / "media-result.json").write_text(json.dumps(result, indent=2) + "\n")
        print(json.dumps({k: v for k, v in row.items() if k != "viewers"}), flush=True)
    if args.rtc_levels:
        if (any(not 1 <= n <= 32 for n in args.rtc_levels) or
                not os.environ.get("MEDIA_BENCH_CHROME") or not os.environ.get("MEDIA_BENCH_PLAYWRIGHT")):
            parser.error("WebRTC requires bounded levels, MEDIA_BENCH_CHROME and MEDIA_BENCH_PLAYWRIGHT")
        setting = run / "rtc-setting.json"
        setting.write_text(json.dumps(dict(cameras=cameras, hold=args.hold, base=BASE)))
        subprocess.run(["node", "scripts/media-bench/webrtc_load.mjs", str(setting),
                        str(run / "webrtc-result.json"), *map(str, args.rtc_levels)], check=True)
        eventually(lambda: not (zlm("getMediaList", app="onvif-preview").get("data") or []))
    # Saturation is allowed to shed excess viewers, never to starve work inside the configured quota.
    for row in result["stages"]:
        assert row["outcomes"].get("ok", 0) == min(row["attempted"], 16), row["outcomes"]
        assert set(row["outcomes"]) <= {"ok", "http_503", "preview_429"}, row["outcomes"]
        assert row["peak_simultaneously_decoding"] == min(row["attempted"], 16), row
        assert row["control_probe"]["failures"] == 0, row["control_probe"]
        if row["mixed"]:
            assert row["mixed"]["prior_clip_playback"]["outcome"] == row["mixed"]["new_clip_playback"]["outcome"] == "ok"


if __name__ == "__main__":
    main()
