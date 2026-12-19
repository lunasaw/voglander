"""Same-session ONVIF replay over TCP. The parent owns the worker and its single command pipe."""
from datetime import datetime, timedelta
import math
import os
import re
import select
import signal
import sys
import time
from urllib.parse import urljoin, urlsplit

from profile_g_rtsp import Connection, content, field, fields, video

CLOCK = "%Y%m%dT%H%M%SZ"
REPLAY = {"Require": "onvif-replay"}
COMMAND_TIMEOUT = 2.0
MAX_WALL_SECONDS = 3600


def same_origin(uri, target):
    reference, address = urlsplit(uri), urlsplit(target)
    if ((address.scheme, address.hostname, address.port or 554) !=
            (reference.scheme, reference.hostname, reference.port or 554)
            or address.username is not None or address.password is not None or address.fragment
            or not re.fullmatch(r"[!-~]{1,4096}", target)):
        raise ValueError()
    return target


def describe(response, uri):
    """Select only the H.264 track and reject cross-origin control or aggregate addresses."""
    base = same_origin(uri, field(response, b"Content-Base") or uri)
    if field(response, b"Content-Type").split(";")[0].lower() != "application/sdp":
        raise ValueError()
    session, *tracks = re.split(r"(?m)^m=", content(response).decode("utf-8"))
    def control(text):
        values = re.findall(r"(?m)^a=control:(\S+)\s*$", text)
        if len(values) > 1:
            raise ValueError()
        if not values or values[0] == "*":
            return base
        return same_origin(uri, urljoin(base, values[0]))
    for track in tracks:
        if not track.startswith("video "):
            continue
        codec = re.search(r"(?im)^a=rtpmap:([0-9]{1,3}) H264/90000\s*$", track)
        if codec:
            payload = int(codec.group(1))
            params = re.search(rf"(?im)^a=fmtp:{payload} .*?sprop-parameter-sets=([^;\s]+)", track)
            return control(session), control(track), payload, params.group(1) if params else ""
    raise ValueError()


def session_id(response):
    return field(response, b"Session").split(";", 1)[0].strip()


class Replay:
    def __init__(self, config, window, seconds, output):
        self.connection = Connection(config)
        self.uri = same_origin(config["uri"], config["uri"])
        self.session = None
        self.start = datetime.strptime(config["from"], "%Y-%m-%dT%H:%M:%SZ")
        self.seconds, self.window, self.output = seconds, window.decode("ascii"), output
        self.paused, self.rate, self.remaining = False, 1.0, seconds
        self.last_seq = 0

    def emit(self, value):
        os.write(self.output, (value + "\n").encode("ascii"))

    def stop(self, *_):
        self.connection.stopping = True

    def setup(self, deadline):
        rtsp = self.connection
        rtsp.open(deadline)
        with rtsp.exchange("OPTIONS", self.uri, {}, deadline) as (response, status):
            methods = {item.strip().upper() for value in fields(response, b"Public") for item in value.split(",")}
            self.control = status == 200 and {"PAUSE", "PLAY"} <= methods
        with rtsp.exchange("DESCRIBE", self.uri, {"Accept": "application/sdp"}, deadline) as (response, status):
            if status != 200:
                raise ValueError()
            self.uri, track, payload, params = describe(response, self.uri)
        transport = "RTP/AVP/TCP;unicast;interleaved=0-1"
        with rtsp.exchange("SETUP", track, dict(REPLAY, Transport=transport), deadline) as (response, status):
            session = session_id(response)
            if status != 200 or not re.fullmatch(r"[A-Za-z0-9$_.+\-]{1,256}", session):
                raise ValueError()
            self.session = session
            accepted = field(response, b"Transport").replace(" ", "").lower().split(";")
            if accepted[0] != "rtp/avp/tcp" or "interleaved=0-1" not in accepted:
                raise ValueError()
        return payload, params

    def update(self):
        now = time.monotonic()
        if not self.paused:
            self.remaining -= (now - self.updated) * self.rate
        self.updated = now

    def execute(self, command):
        action, *args = command
        headers = dict(REPLAY, Session=self.session)
        if action == "PAUSE" and not args:
            method = "PAUSE"
        else:
            # ONVIF Streaming §6.5 and §6.10. Never queue a new range behind
            # the current one. A resume omits Range to use the actual pause point.
            method = "PLAY"
            headers.update({"Immediate": "yes", "Rate-Control": "yes"})
            if action == "SEEK" and len(args) == 2:
                start, end = map(int, args)
                if not 0 <= start < end <= self.seconds:
                    return "REJECTED"
                dates = [(self.start + timedelta(seconds=n)).strftime(CLOCK) for n in (start, end)]
                headers["Range"] = "clock=" + "-".join(dates)
            elif action == "SPEED" and len(args) == 1:
                speed = float(args[0])
                if not math.isfinite(speed) or not .25 <= speed <= 8:
                    return "REJECTED"
                headers["Scale"] = args[0]
            elif action != "RESUME" or args:
                return "REJECTED"
        with self.connection.exchange(method, self.uri, headers, time.monotonic() + COMMAND_TIMEOUT) as (reply, status):
            if status in (405, 501, 551):
                return "UNSUPPORTED"
            if status != 200 or session_id(reply) != self.session:
                return "REJECTED"
            if action == "SEEK":
                accepted = field(reply, b"Range")
                if not accepted:
                    return "UNSUPPORTED"
                if accepted != headers["Range"]:
                    return "REJECTED"
            if action == "SPEED":
                accepted = field(reply, b"Scale")
                if not accepted:
                    return "UNSUPPORTED"
                if float(accepted) != speed or field(reply, b"Rate-Control").lower() == "no":
                    return "REJECTED"
        self.update()
        self.paused = action == "PAUSE"
        if action == "SPEED":
            self.rate = speed
        if action == "SEEK":
            self.remaining = end - start
        return "OK"

    def read_command(self):
        line = sys.stdin.buffer.readline(97)
        if not line:
            self.stop()
            return
        if len(line) > 96 or not line.endswith(b"\n"):
            raise ValueError()
        sequence, *command = line.decode("ascii").split()
        number = int(sequence)
        if number <= self.last_seq or number > 2**32 - 1:
            raise ValueError()
        self.last_seq = number
        try:
            result = self.execute(command)
        except (TimeoutError, ValueError):
            result = "REJECTED"
        self.emit(f"{number} {result}")

    def play(self, check_media):
        rtsp = self.connection
        self.updated = time.monotonic()
        deadline = self.updated + MAX_WALL_SECONDS + 6
        heartbeat = self.updated + 10
        self.emit("CONTROL" if self.control else "PLAYBACK")
        inputs = [rtsp.fd, 0] if self.control else [rtsp.fd]
        while not rtsp.stopping and time.monotonic() < deadline:
            self.update()
            if not self.paused and self.remaining < -6 * self.rate:
                break
            check_media()
            ready = select.select(inputs, [], [], .05)[0]
            if 0 in ready:
                self.read_command()
            elif rtsp.fd in ready:
                # This also consumes late control replies, never as new confirmations.
                with rtsp.read(time.monotonic() + 1):
                    pass
            if time.monotonic() >= heartbeat and not rtsp.stopping:
                with rtsp.exchange("OPTIONS", self.uri, {"Session": self.session}, time.monotonic() + 1):
                    pass
                heartbeat = time.monotonic() + 10

    def run(self):
        signal.signal(signal.SIGTERM, self.stop)
        signal.signal(signal.SIGINT, self.stop)
        rtsp = self.connection
        try:
            deadline = time.monotonic() + 6
            payload, params = self.setup(deadline)
            with video(rtsp, payload, params) as check_media:
                headers = dict(REPLAY, Session=self.session, Range=self.window)
                with rtsp.exchange("PLAY", self.uri, headers, deadline) as (reply, status):
                    if status != 200:
                        raise ValueError()
                    self.control = self.control and session_id(reply) == self.session
                self.play(check_media)
        except OSError:
            # A signal interrupted an in-flight exchange. Finish the same
            # one-shot cleanup as when the stop was seen in the media loop.
            if not rtsp.stopping:
                raise
        finally:
            try:
                if self.session:
                    rtsp.stopping = False
                    # Drain the reply before closing TCP, including any final interleaved packets.
                    with rtsp.exchange("TEARDOWN", self.uri, {"Session": self.session}, time.monotonic() + .5):
                        pass
            finally:
                rtsp.close()
