#!/usr/bin/env python3
"""Opt-in GB28181 audio sink. Loopback test fixture only; no speakers or real camera."""
import argparse
import hashlib
import json
import math
import os
import re
import selectors
import socket
import struct
import time
import uuid
from urllib.parse import urlencode
from urllib.request import urlopen
from collections import defaultdict
from xml.etree import ElementTree


def log(kind, **data):
    print(json.dumps(dict(event=kind, **data), ensure_ascii=False), flush=True)


def tag():
    return uuid.uuid4().hex[:16]


def sip(raw):
    head, _, body = raw.partition(b"\r\n\r\n")
    start, *lines = head.decode("utf-8", "replace").split("\r\n")
    headers = defaultdict(list)
    for line in lines:
        key, _, value = line.partition(":")
        if key and value: headers[key.lower()].append(value.strip())
    return start, headers, body


def message(line, headers, body=b""):
    prefix = "\r\n".join([line, *(f"{k}: {v}" for k, v in headers), f"Content-Length: {len(body)}", "", ""])
    return prefix.encode("ascii") + body


def pcma(a):
    a ^= 0x55
    x = (a & 15) << 4
    seg = (a & 0x70) >> 4
    if seg == 0: x += 8
    elif seg == 1: x += 0x108
    else: x = (x + 0x108) << (seg - 1)
    return x if a & 0x80 else -x


def meter(samples):
    rms = math.sqrt(sum(x * x for x in samples) / len(samples))
    window = samples[-min(8000, len(samples)):]
    def power(hz):
        q = 2 * math.pi * hz / 8000
        return sum(x*math.sin(q*i) for i,x in enumerate(window))**2 + sum(x*math.cos(q*i) for i,x in enumerate(window))**2
    tone = max((500, 700, 1000, 1500), key=power)
    return round(rms), tone


def run(a):
    host = "127.0.0.1"
    peer = (host, a.platform_port)
    for value in (a.device, a.channel, a.platform):
        if not re.fullmatch(r"\d{20}", value): raise ValueError("Expected isolated fixture GB IDs")
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as signaling, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as audio:
        signaling.bind((host, a.sip_port))
        audio.bind((host, 0))
        local_port, media_port = signaling.getsockname()[1], audio.getsockname()[1]
        contact = f"<sip:{a.device}@{host}:{local_port}>"
        origin = f"<sip:{a.device}@{host}>;tag={tag()}"
        target = f"<sip:{a.platform}@{host}:{a.platform_port}>"
        uri = f"sip:{a.platform}@{host}:{a.platform_port}"
        reg_call = tag() + "@" + host
        seq = 0
        registered = False
        challenge = None
        dialog = None
        live_calls = {}
        offered_ssrc = None
        samples = []
        packets = 0
        last_audio = 0
        acked = False

        def request(method, body=b"", extra=(), call=None):
            nonlocal seq
            seq += 1
            headers = [("Via", f"SIP/2.0/UDP {host}:{local_port};branch=z9hG4bK{tag()};rport"),
                       ("Max-Forwards", "70"), ("From", origin), ("To", target),
                       ("Call-ID", call or tag() + "@" + host), ("CSeq", f"{seq} {method}"), ("Contact", contact)]
            if body: headers.append(("Content-Type", "Application/MANSCDP+xml"))
            signaling.sendto(message(f"{method} {uri} SIP/2.0", headers + list(extra), body), peer)

        def register():
            extra = [("Expires", "180")]
            if challenge:
                realm, nonce = challenge["realm"], challenge["nonce"]
                def md5(v): return hashlib.md5(v.encode()).hexdigest()
                ha1 = md5(f"{a.device}:{realm}:{a.password}")
                ha2 = md5(f"REGISTER:{uri}")
                data = f'username="{a.device}", realm="{realm}", nonce="{nonce}", uri="{uri}", algorithm=MD5'
                if "qop" in challenge and "auth" in challenge["qop"].split(","):
                    cn = tag()
                    signed = md5(f"{ha1}:{nonce}:00000001:{cn}:auth:{ha2}")
                    data += f', qop=auth, nc=00000001, cnonce="{cn}"'
                else: signed = md5(f"{ha1}:{nonce}:{ha2}")
                extra.append(("Authorization", f'Digest {data}, response="{signed}"'))
            request("REGISTER", extra=extra, call=reg_call)

        def respond(headers, remote, code, body=b""):
            to = headers["to"][0]
            if ";tag=" not in to: to += f";tag={tag()}"
            copied = [("Via", v) for v in headers["via"]] + [
                ("From", headers["from"][0]), ("To", to), ("Call-ID", headers["call-id"][0]),
                ("CSeq", headers["cseq"][0]), ("Contact", contact)]
            if body: copied.append(("Content-Type", "application/sdp"))
            signaling.sendto(message("SIP/2.0 " + code, copied, body), remote)

        def catalog(sn):
            reply = f"""<?xml version="1.0"?><Response><CmdType>Catalog</CmdType><SN>{sn}</SN>
<DeviceID>{a.device}</DeviceID><SumNum>1</SumNum><DeviceList Num="1"><Item>
<DeviceID>{a.channel}</DeviceID><Name>Talk Fixture</Name><Manufacturer>Voglander</Manufacturer><Model>Loopback</Model>
<Owner>Lab</Owner><CivilCode>34020000</CivilCode><Parental>0</Parental><ParentID>{a.device}</ParentID>
<SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay><Secrecy>0</Secrecy><Status>ON</Status>
</Item></DeviceList></Response>""".encode()
            request("MESSAGE", reply)

        def zlm(operation, **params):
            endpoint = f"http://127.0.0.1:{a.zlm_port}/index/api/{operation}"
            query = urlencode(dict(params, secret=os.environ["GB_TALK_ZLM_SECRET"], vhost="__defaultVhost__",
                                   app="live", stream="talk_fixture_video"))
            with urlopen(endpoint + "?" + query, timeout=3) as response:
                result = json.load(response)
            if result.get("code") != 0: raise RuntimeError("Fixture media API denied")

        started = time.monotonic()
        next_registration = started + 4
        register()
        with selectors.DefaultSelector() as sel:
            sel.register(signaling, selectors.EVENT_READ, "sip")
            sel.register(audio, selectors.EVENT_READ, "rtp")
            while time.monotonic() < started + a.duration:
                for item, _ in sel.select(.2):
                    raw, sender = item.fileobj.recvfrom(20_000)
                    if sender[0] != host: continue
                    if item.data == "rtp":
                        if not dialog or not acked or len(raw) != 172 or raw[0] != 0x80 or raw[1] & 127 != 8: continue
                        if struct.unpack_from("!I", raw, 8)[0] != offered_ssrc: continue
                        samples.extend(map(pcma, raw[12:]))
                        samples[:] = samples[-8000:]
                        packets += 1
                        last_audio = time.monotonic()
                        if packets % 10 == 0: log("media", packets=packets, rms=meter(samples)[0], tone_hz=meter(samples)[1])
                        continue
                    line, headers, body = sip(raw)
                    if line.startswith("SIP/2.0"):
                        if headers["call-id"] != [reg_call] or not headers["cseq"][0].endswith(" REGISTER"): continue
                        if line.startswith("SIP/2.0 401") and not challenge:
                            fields = headers["www-authenticate"][0]
                            challenge = dict(re.findall(r'(\w+)\s*=\s*"([^"]*)"', fields))
                            register()
                        elif line.startswith("SIP/2.0 200") and not registered:
                            registered = True
                            log("registered", device=a.device)
                            catalog(3)
                        continue
                    method = line.split(" ")[0]
                    if method == "MESSAGE":
                        respond(headers, sender, "200 OK")
                        try:
                            xml = ElementTree.fromstring(body)
                            sn = xml.findtext("SN") or "1"
                            if xml.tag == "Query" and xml.findtext("CmdType") == "Catalog" and sn.isdecimal(): catalog(sn)
                        except ElementTree.ParseError: pass
                    elif method == "INVITE":
                        offer = body.decode("ascii", "replace")
                        match = re.search(r"(?m)^y=(\d{1,10})\r?$", offer)
                        if registered and a.zlm_port and match and "s=Play\r\n" in offer and "c=IN IP4 127.0.0.1" in offer:
                            media = re.search(r"(?m)^m=video (\d{1,5}) RTP/AVP (\d{1,3})", offer)
                            if media and 1024 <= int(media[1]) <= 65535:
                                call = headers["call-id"][0]
                                live_calls[call] = (match[1], media[1])
                                live = (f"v=0\r\no={a.channel} 0 0 IN IP4 {host}\r\ns=Play\r\nc=IN IP4 {host}\r\n"
                                        f"t=0 0\r\nm=video 30091 RTP/AVP {media[2]}\r\na=sendonly\r\n"
                                        f"a=rtpmap:{media[2]} PS/90000\r\ny={match[1]}\r\n").encode()
                                respond(headers, sender, "200 OK", live)
                                continue
                        if not registered or "s=Talk\r\n" not in offer or "a=sendonly" not in offer or not match:
                            respond(headers, sender, "488 Not Acceptable Here")
                            continue
                        dialog = headers["call-id"][0]
                        offered_ssrc = int(match[1])
                        samples.clear()
                        packets = 0
                        acked = False
                        log("invite", addressed_to_channel=f"sip:{a.channel}@" in line)
                        response = (f"v=0\r\no={a.channel} 0 0 IN IP4 {host}\r\ns=Talk\r\nc=IN IP4 {host}\r\n"
                                    f"t=0 0\r\nm=audio {media_port} RTP/AVP 8\r\na=recvonly\r\na=rtpmap:8 PCMA/8000\r\n").encode()
                        respond(headers, sender, "200 OK", response)
                    elif method == "ACK" and headers["call-id"][0] in live_calls and a.zlm_port:
                        ssrc, port = live_calls[headers["call-id"][0]]
                        try:
                            zlm("startSendRtp", ssrc=ssrc, dst_url=host, dst_port=port, is_udp=1)
                            log("video_ack")
                        except (OSError, RuntimeError):
                            log("video_registration_failed")
                    elif method == "ACK" and headers["call-id"] == [dialog]:
                        acked = True
                        log("ack")
                    elif method == "BYE":
                        respond(headers, sender, "200 OK")
                        if headers["call-id"][0] in live_calls:
                            ssrc, _ = live_calls.pop(headers["call-id"][0])
                            try: zlm("stopSendRtp", ssrc=ssrc)
                            except (OSError, RuntimeError): pass
                        if headers["call-id"] == [dialog]:
                            log("bye", packets=packets, millis_since_audio=round((time.monotonic()-last_audio)*1000) if packets else None)
                            dialog = None
                if not registered and time.monotonic() > next_registration:
                    register()
                    next_registration = time.monotonic() + 4


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--device", default="34020000001320000091")
    p.add_argument("--channel", default="34020000001320000092")
    p.add_argument("--platform", default="34020000002000000001")
    p.add_argument("--platform-port", type=int, default=5060)
    p.add_argument("--sip-port", type=int, default=0)
    p.add_argument("--duration", type=int, default=120)
    p.add_argument("--zlm-port", type=int, default=0)
    args = p.parse_args()
    args.password = os.environ["GB_TALK_FIXTURE_PASSWORD"]
    run(args)
