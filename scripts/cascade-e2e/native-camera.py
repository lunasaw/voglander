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
from xml.sax.saxutils import escape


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


def alaw(sample):
    magnitude = sample >> 3
    mask = 0x55 if magnitude < 0 else 0xd5
    if magnitude < 0:
        magnitude = -magnitude - 1
    segment = next((i for i in range(8) if magnitude < (32 << i)), 8)
    if segment == 8:
        return 0x7f ^ mask
    return ((segment << 4) | ((magnitude >> (1 if segment < 2 else segment)) & 15)) ^ mask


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
    import ipaddress
    if not ipaddress.IPv4Address(a.platform_host).is_loopback:
        raise ValueError("Fixture platform must remain on a local loopback address")
    peer = (a.platform_host, a.platform_port)
    for value in (a.device, a.channel, a.platform):
        if not re.fullmatch(r"\d{20}", value): raise ValueError("Expected isolated fixture GB IDs")
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as signaling, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as audio:
        signaling.bind((host, a.sip_port))
        audio.bind((host, 0))
        local_port, media_port = signaling.getsockname()[1], audio.getsockname()[1]
        contact = f"<sip:{a.device}@{host}:{local_port}>"
        origin = f"<sip:{a.device}@{host}>;tag={tag()}"
        target = f"<sip:{a.platform}@{a.platform_host}:{a.platform_port}>"
        uri = f"sip:{a.platform}@{a.platform_host}:{a.platform_port}"
        reg_call = tag() + "@" + host
        seq = 0
        registered = False
        native_ptz_moving = False
        challenge = None
        dialog = None
        live_calls = {}
        archive_controls = {}
        offered_ssrc = None
        return_target = None
        return_seq = 0
        return_at = 0
        return_index = 0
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

        def record_info(sn, query):
            start = query.findtext("StartTime")
            end = query.findtext("EndTime")
            if not start or not end:
                log("record_query_invalid")
                return
            log("record_query", sn=sn, target=query.findtext("DeviceID"), start=start, end=end)
            name = "Cascade fixture segment"
            if a.verify_ptz and start.startswith("2026-12-05T11:"):
                xml = (f'<Response><CmdType>RecordInfo</CmdType><SN>{sn}</SN>'
                       f'<DeviceID>{a.device}</DeviceID><SumNum>0</SumNum><RecordList Num="0"/>'
                       '</Response>')
                request("MESSAGE", xml.encode())
                log("record_reply", sn=sn, segments=0)
                return
            item = (f"<Item><DeviceID>{a.channel}</DeviceID><Name>{name}</Name>"
                    f"<StartTime>{escape(start)}</StartTime><EndTime>{escape(end)}</EndTime>"
                    "<Secrecy>0</Secrecy><Type>time</Type><FileSize>12400</FileSize>"
                    "<FilePath>fixture-001.ps</FilePath></Item>")
            xml = (f'<?xml version="1.0"?><Response><CmdType>RecordInfo</CmdType><SN>{sn}</SN>'
                   f'<DeviceID>{a.device}</DeviceID><SumNum>1</SumNum><RecordList Num="1">{item}</RecordList>'
                   '</Response>')
            request("MESSAGE", xml.encode())
            log("record_reply", sn=sn, segments=1)

        def zlm(operation, source="talk_fixture_video", **params):
            endpoint = f"http://127.0.0.1:{a.zlm_port}/index/api/{operation}"
            query = urlencode(dict(params, secret=os.environ["GB_TALK_ZLM_SECRET"], vhost="__defaultVhost__",
                                   app="live", stream=source))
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
                for item, _ in sel.select(.005 if return_target and acked else .2):
                    raw, sender = item.fileobj.recvfrom(20_000)
                    if sender[0] != (a.platform_host if item.data == "sip" else host): continue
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
                            if xml.tag == "Query" and sn.isdecimal():
                                if xml.findtext("CmdType") == "Catalog":
                                    catalog(sn)
                                elif xml.findtext("CmdType") == "RecordInfo":
                                    record_info(sn, xml)
                            if a.verify_ptz and xml.tag == "Control" and xml.findtext("CmdType") == "DeviceControl":
                                code = xml.findtext("PTZCmd", "")
                                target_id = xml.findtext("DeviceID")
                                if re.fullmatch(r"[0-9a-fA-F]{16}", code):
                                    frame = bytes.fromhex(code)
                                    if frame[0] == 0xa5 and sum(frame[:-1]) % 256 == frame[-1] and target_id == a.channel:
                                        if frame[3] == 1 and frame[4] > 0:
                                            native_ptz_moving = True
                                            log("gb_camera_ptz_state", target=target_id, moving=True, pan_speed=frame[4])
                                        elif frame[3] == 0 and native_ptz_moving:
                                            native_ptz_moving = False
                                            log("gb_camera_ptz_state", target=target_id, moving=False)
                                    else:
                                        log("gb_camera_ptz_rejected", target=target_id)
                        except ElementTree.ParseError: pass
                    elif method == "INVITE":
                        offer = body.decode("ascii", "replace")
                        match = re.search(r"(?m)^y=(\d{1,10})\r?$", offer)
                        if registered and a.zlm_port and match and ("s=play\r\n" in offer.lower() or "s=playback\r\n" in offer.lower()) and "c=IN IP4 127.0.0.1" in offer:
                            media = re.search(r"(?m)^m=video (\d{1,5}) RTP/AVP (\d{1,3})", offer)
                            if media and 1024 <= int(media[1]) <= 65535:
                                call = headers["call-id"][0]
                                source = "talk_fixture_video"
                                mode='Playback' if 's=playback\r\n' in offer.lower() else 'Play'
                                if mode=='Playback':
                                    clock=re.search(r'(?m)^t=([^\r\n]+)',offer)
                                    uri_row=re.search(r'(?m)^u=([^\r\n]+)',offer)
                                    log('gb_playback_invite',call=call,channelAddressed=(f'sip:{a.channel}@' in line),
                                        deviceAddressed=(f'sip:{a.device}@' in line),window=clock[1] if clock else None,
                                        sdpUri=uri_row[1] if uri_row else None)
                                    if os.getenv('CASCADE_VALIDATE_ARCHIVE_WINDOW') == 'true':
                                        window=clock[1] if clock else ''
                                        if f'sip:{a.channel}@' not in line or not uri_row or uri_row[1].split(':')[0] != a.channel:
                                            log('gb_archive_fixture_rejected',reason='wrong_channel')
                                            respond(headers,sender,"488 Not Acceptable Here")
                                            continue
                                        source={'4005453600 4005453640':'archive_red',
                                                '4005453660 4005453700':'archive_blue'}.get(window)
                                        if source is None:
                                            log('gb_archive_fixture_rejected',reason='no_recording_in_window',window=window)
                                            respond(headers,sender,"488 Not Acceptable Here")
                                            continue
                                live_calls[call] = (match[1], media[1], source)
                                live = (f"v=0\r\no={a.channel} 0 0 IN IP4 {host}\r\ns={mode}\r\nc=IN IP4 {host}\r\n"
                                        f"t=0 0\r\nm=video 30091 RTP/AVP {media[2]}\r\na=sendonly\r\n"
                                        f"a=rtpmap:{media[2]} PS/90000\r\ny={match[1]}\r\n").encode()
                                respond(headers, sender, "200 OK", live)
                                continue
                        duplex = "a=sendrecv\r\n" in offer
                        audio_port = re.search(r"(?m)^m=audio (\d{1,5}) RTP/AVP 8", offer)
                        if not registered or "s=Talk\r\n" not in offer or not match or not audio_port or (not duplex and "a=sendonly" not in offer):
                            respond(headers, sender, "488 Not Acceptable Here")
                            continue
                        dialog = headers["call-id"][0]
                        offered_ssrc = int(match[1])
                        samples.clear()
                        packets = 0
                        acked = False
                        return_target = (host, int(audio_port[1])) if duplex and "c=IN IP4 127.0.0.1" in offer \
                            and 1024 <= int(audio_port[1]) <= 65535 else None
                        return_seq = return_index = 0
                        return_at = time.monotonic()
                        direction = "sendrecv" if return_target else "recvonly"
                        log("invite", addressed_to_channel=f"sip:{a.channel}@" in line, duplex=bool(return_target))
                        response = (f"v=0\r\no={a.channel} 0 0 IN IP4 {host}\r\ns=Talk\r\nc=IN IP4 {host}\r\n"
                                    f"t=0 0\r\nm=audio {media_port} RTP/AVP 8\r\na={direction}\r\na=rtpmap:8 PCMA/8000\r\n").encode()
                        respond(headers, sender, "200 OK", response)
                    elif method == "ACK" and headers["call-id"][0] in live_calls and a.zlm_port:
                        ssrc, port, source = live_calls[headers["call-id"][0]]
                        try:
                            zlm("startSendRtp", source=source, ssrc=ssrc, dst_url=host, dst_port=port, is_udp=1)
                            log("video_ack")
                        except (OSError, RuntimeError):
                            log("video_registration_failed")
                    elif method == "ACK" and headers["call-id"] == [dialog]:
                        acked = True
                        log("ack")
                    elif method == "INFO":
                        call=headers["call-id"][0]
                        command=body.decode("ascii","replace")
                        rows=command.splitlines()
                        fields={k.lower():v.strip() for row in rows[1:] for k,sep,v in [row.partition(":")] if sep}
                        known=call in live_calls
                        log('gb_playback_info',call=call,knownDialog=known,
                            verb=rows[0].split()[0] if rows and rows[0] else '',
                            scale=fields.get('scale'),range=fields.get('range'),
                            correctTarget=f'sip:{a.channel}@' in line or f'sip:{a.device}@' in line)
                        if os.getenv('CASCADE_VALIDATE_ARCHIVE_INFO')=='true' and known:
                            state=archive_controls.setdefault(call,dict(paused=False,seek=0,scale=1))
                            action=rows[0].split()[0] if rows else ''
                            ssrc,port,source=live_calls[call]
                            try:
                                if action=='PAUSE':
                                    zlm("stopSendRtp",source=source,ssrc=ssrc)
                                    state['paused']=True
                                elif fields.get('scale') is not None:
                                    scale=float(fields['scale'])
                                    if scale==6:
                                        log('gb_archive_control_ignored',call=call,scale=scale)
                                        continue
                                    if scale==4:
                                        log('gb_archive_control_rejected',call=call,scale=scale)
                                        respond(headers,sender,'488 Not Acceptable Here')
                                        continue
                                    state['scale']=scale
                                elif fields.get('range','').lower().startswith('npt=') and 'now' not in fields['range'].lower():
                                    state['seek']=int(fields['range'][4:].split('-')[0])
                                elif action=='PLAY':
                                    if state['paused']:
                                        zlm("startSendRtp",source=source,ssrc=ssrc,dst_url=host,dst_port=port,is_udp=1)
                                    state['paused']=False
                                else:
                                    respond(headers,sender,'400 Bad Request')
                                    continue
                            except (ValueError,RuntimeError,OSError):
                                respond(headers,sender,'500 Server Internal Error')
                                continue
                            log('gb_archive_control_applied',call=call,source=source,action=action,state=state.copy())
                        respond(headers,sender,"200 OK" if known else "481 Call/Transaction Does Not Exist")
                    elif method == "BYE":
                        respond(headers, sender, "200 OK")
                        if headers["call-id"][0] in live_calls:
                            ssrc, _, source = live_calls.pop(headers["call-id"][0])
                            try: zlm("stopSendRtp", source=source, ssrc=ssrc); log("gb_archive_relay_bye",source=source)
                            except (OSError, RuntimeError): pass
                        if headers["call-id"] == [dialog]:
                            log("bye", packets=packets, millis_since_audio=round((time.monotonic()-last_audio)*1000) if packets else None)
                            dialog = None
                            return_target = None
                if return_target and dialog and acked and time.monotonic() >= return_at:
                    header = struct.pack("!BBHII", 0x80, 8, return_seq & 65535, return_index & 0xffffffff, 0x76543210)
                    tone = bytes(alaw(round(8200 * math.sin(2 * math.pi * 700 * (return_index + i) / 8000))) for i in range(160))
                    audio.sendto(header + tone, return_target)
                    return_seq += 1
                    return_index += 160
                    return_at = time.monotonic() + .020
                    if return_seq in (10, 20, 30):
                        log("return_media", packets=return_seq, tone_hz=700)
                if not registered and time.monotonic() > next_registration:
                    register()
                    next_registration = time.monotonic() + 4


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--device", default="34020000001320000091")
    p.add_argument("--channel", default="34020000001320000092")
    p.add_argument("--platform", default="34020000002000000001")
    p.add_argument("--platform-host", default="127.0.0.1")
    p.add_argument("--platform-port", type=int, default=5060)
    p.add_argument("--sip-port", type=int, default=0)
    p.add_argument("--duration", type=int, default=120)
    p.add_argument("--zlm-port", type=int, default=0)
    p.add_argument("--verify-ptz", action="store_true")
    args = p.parse_args()
    args.password = os.environ["GB_TALK_FIXTURE_PASSWORD"]
    run(args)
