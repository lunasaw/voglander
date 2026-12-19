"""HTTP/SIP/RTSP acceptance for the explicitly enabled synthetic replay controller."""
from contextlib import ExitStack
import json
from pathlib import Path
import select
import subprocess
import time


class Frames:
    """Continuously decode both actual upper ZLM outputs without duplicating paused frames."""
    def __init__(self, stream, directory, name):
        self.log = Path(directory, name + "-decode.log").open("wb")
        self.frames = bytearray()
        self.process = subprocess.Popen([
            "ffmpeg", "-xerror", "-v", "error", "-threads", "1", "-fflags", "nobuffer", "-flags", "low_delay",
            "-probesize", "2048", "-analyzeduration", "100000", "-rw_timeout", "6000000",
            "-i", f"http://127.0.0.1:19082/rtp/{stream}.live.flv", "-map", "0:v:0", "-fps_mode", "passthrough",
            # Retain FLV's millisecond clock. At 2x, rounding output DTS to the
            # initially detected 10 fps would collapse adjacent decoded frames.
            "-enc_time_base:v", "1:1000", "-vf", "scale=1:1", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1",
        ], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.log, bufsize=0)

    def close(self):
        try:
            self.process.communicate(input=b"q\n", timeout=3)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
            raise
        finally:
            self.process.stdout.close()
            self.log.close()
        assert self.process.returncode == 0 and Path(self.log.name).stat().st_size == 0, "FFmpeg reported decoding errors"

    def read(self, timeout):
        end = time.monotonic() + timeout
        while True:
            stream = self.process.stdout
            if not select.select([stream], [], [], max(0, end - time.monotonic()))[0]:
                break
            block = stream.read(4096)
            assert block and self.process.poll() is None, "Upper archive stream closed early"
            self.frames.extend(block)
        count = len(self.frames) // 3
        colors = []
        for i in range(count):
            rgb = list(self.frames[i*3:i*3+3])
            primary = rgb.index(max(rgb))
            assert rgb[primary] > 180 and all(v < 60 for j, v in enumerate(rgb) if j != primary), rgb
            colors.append("RGB"[primary])
        del self.frames[:count*3]
        return colors


def measure(first, second, seconds):
    # Both decoders keep reading from ZLM. Their tiny 3-byte samples fit in each
    # pipe, including the initial cached GOP delivered to a new reader.
    first.read(0)
    second.read(0)
    frames = first.read(seconds)
    other = second.read(0)
    assert len(other) >= int(6 * seconds) and set(other) == {"B"}, (len(other), set(other))
    return frames, len(other)


def verify(wire, upper, camera):
    wire.provision_synthetic_camera_trust(camera)
    trace = Path(wire.RUN, "lower/profileg-wire.jsonl")

    def rows():
        return [json.loads(line) for line in trace.read_text().splitlines() if line.startswith("{")]

    def sessions():
        return wire.db("upper", "SELECT stream_id,call_id,status,session_type FROM tb_media_session "
                       "WHERE stream_id IN (?,?) ORDER BY stream_id", *streams)

    def listeners():
        url = f"http://127.0.0.1:19082/index/api/listRtpServer?secret={wire.SECRET}"
        with wire.urlopen(url, timeout=4) as result:
            response = json.load(result)
        assert response.get("code") == 0
        return {row["stream_id"]: row["port"] for row in response.get("data") or [] if row["stream_id"] in streams}

    def publishers():
        return {row["stream"] for row in wire.media(18082, "onvif-cascade-archive")}

    def control(action, value=None, rejected=None):
        fields = dict(streamId=streams[0], action=action)
        if value is not None:
            fields["param"] = str(value)
        try:
            result = upper.api("/api/v1/playback/control", "POST", fields)
        except RuntimeError as exc:
            expected = "不支持同会话控制" if rejected == 501 else f"SIP {rejected}"
            assert rejected is not None and expected in str(exc), str(exc)
        else:
            assert rejected is None and result is True, (action, value, rejected)

    streams, calls = [], []
    try:
        for minute in (2, 4):
            selected = dict(deviceId=wire.CHILD, channelId=wire.ALIAS, streamMode="UDP",
                            startTime=f"2026-06-01T08:0{minute}:00", endTime=f"2026-06-01T08:0{minute+1}:00")
            invite = upper.api("/api/v1/playback/start", "POST", selected)
            streams.append(invite["streamId"])
            calls.append(invite["callId"])
            wire.wait_media(19082, "rtp", streams[-1], True, "No upper archive", 15)
        assert len(set(streams)) == len(set(calls)) == 2
        expected = sorted((stream, call, 1, "PLAYBACK") for stream, call in zip(streams, calls))
        wire.until(lambda: sessions() == expected, "Both original upper SIP sessions must be active", 5)
        lower = publishers()
        ports = listeners()
        assert len(lower) == len(ports) == len(set(ports.values())) == 2
        try:
            wire.Http(19181).api("/api/v1/playback/control", "POST", dict(streamId=streams[0], action="PLAY_RESUME"))
        except RuntimeError as exc:
            assert "HTTP 401" in str(exc)
        else:
            raise AssertionError("Anonymous control succeeded")
        assert not any(r["method"] == "PAUSE" for r in rows())
        with ExitStack() as stack:
            first = Frames(streams[0], wire.RUN, "first")
            stack.callback(first.close)
            second = Frames(streams[1], wire.RUN, "second")
            stack.callback(second.close)
            wire.until(lambda: first.read(.25), "Missing first video frames", 6)
            wire.until(lambda: second.read(.25), "Missing second video frames", 6)
            before, _ = measure(first, second, 1.5)
            assert len(before) >= 10 and set(before) == {"R"}
            control("PLAY_RESUME")
            first.read(1)  # drain in-flight FLV from before the acknowledged PAUSE
            paused, concurrent = measure(first, second, 1)
            assert not paused, len(paused)
            control("PLAY_NOW")
            resumed, _ = measure(first, second, 1.5)
            assert len(resumed) >= 8 and set(resumed) == {"R"}
            control("PLAY_RANGE", 60, rejected=400)
            control("PLAY_RANGE", 19, rejected=502)  # the camera echoed a different Range
            control("PLAY_RANGE", 21)
            wire.until(lambda: "G" in first.read(.25), "Seek did not reach the requested clip", 5)
            normal, peer_normal = measure(first, second, 2)
            assert len(normal) >= 12 and set(normal) == {"G"}
            control("PLAY_SPEED", 2)
            first.read(.5)
            faster, peer_fast = measure(first, second, 2)
            assert set(faster) == {"G"} and len(faster) > len(normal) * 1.45, (len(faster), len(normal))
            assert abs(peer_fast - peer_normal) <= 5, (peer_fast, peer_normal)
            for speed, status in ((4, 502), (5, 501), (7, 502), (8, 502), (3, 502), (6, 502)):
                control("PLAY_SPEED", speed, rejected=status)
            control("PLAY_SPEED", 1)
            post, _ = measure(first, second, 1.5)
            assert len(post) >= 9 and set(post) == {"G"}
            assert sessions() == expected and publishers() == lower and listeners() == ports
            wire.emit("profile_g_same_dialog_decoded", originalSipDialogs=2, activePublishers=2,
                      anonymous=401, stableRtpPorts=2, initialRed=len(before), paused=len(paused), peerBlueDuringPause=concurrent,
                      resumedRed=len(resumed), normalGreen=len(normal), doubleSpeedGreen=len(faster),
                      peerBlue=[peer_normal, peer_fast], sampleSeconds=2, recoveredGreen=len(post))
    finally:
        for stream in streams:
            upper.api("/api/v1/playback/stop", "POST", dict(streamId=stream))

    for stream in streams:
        wire.wait_media(19082, "rtp", stream, False, "Upper archive leaked", 20)
    wire.wait_media(18082, "onvif-cascade-archive", None, False, "Lower archive leaked", 20)
    closed = sorted((stream, call, 0, "PLAYBACK") for stream, call in zip(streams, calls))
    wire.until(lambda: sessions() == closed, "Upper SIP session leaked", 10)
    wire.until(lambda: not listeners(), "Upper RTP listener leaked", 10)
    events = rows()
    assert {r["session"] for r in events} == {1, 2}
    for number in (1, 2):
        actual = [r for r in events if r["session"] == number]
        methods = [r["method"] for r in actual if r["method"] != "OPTIONS"]
        assert methods.count("SETUP") == methods.count("TEARDOWN") == 1
        assert methods[-1] == "TEARDOWN"
        if number == 2:
            assert methods == ["DESCRIBE", "SETUP", "PLAY", "TEARDOWN"]
    commands = [r for r in events if r["session"] == 1 and r["method"] in ("PAUSE", "PLAY")]
    assert commands[1]["method"] == "PAUSE" and commands[1]["paused"]
    assert commands[2]["method"] == "PLAY" and not commands[2]["paused"] and not commands[2]["utcWindow"]
    assert commands[1]["frames"] == commands[2]["frames"]
    assert [r["utcWindow"] for r in commands if r["utcWindow"]] == [
        "clock=20260601T080200Z-20260601T080300Z",
        "clock=20260601T080219Z-20260601T080300Z",
        "clock=20260601T080221Z-20260601T080300Z",
    ]
    assert [float(r["scale"]) for r in commands if r["scale"]] == [2, 4, 5, 7, 8, 3, 6, 1]
    wire.emit("profile_g_same_session_teardown", setup=2, teardown=2, wrongRange=502, unsupported=501,
              rejected=502, wrongScale=502, wrongSession=502, wrongCseq=502, timeout=502,
              secondSessionUnchanged=True, activeRtp=0, activePublishers=0)
