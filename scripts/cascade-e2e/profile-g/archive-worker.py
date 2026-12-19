#!/usr/bin/env python3
"""Profile G RTSP to FLV adapter prototype; control input on stdin, FLV only on stdout.

Caller must authorize the enrolled device and validate network ownership before invoking.
This worker is separate from the production package; no HTTP/SIP listener is opened.
"""
import ctypes as C
import ipaddress
import json
import os
from pathlib import Path
import re
import signal
import sys
import time
from datetime import datetime, timezone
from urllib.parse import urlsplit

def request(raw):
    if len(raw) > 8192:
        raise ValueError()
    cfg = json.loads(raw)
    expected = {"uri", "from", "to", "username", "password"}
    if not isinstance(cfg, dict) or cfg.keys() - expected or not {"uri","from","to"} <= cfg.keys():
        raise ValueError()
    for k, v in cfg.items():
        if not isinstance(v, str) or len(v) > 2048 or any(ord(c) < 32 or ord(c) == 127 for c in v):
            raise ValueError()
    uri = urlsplit(cfg["uri"])
    ip = ipaddress.ip_address(uri.hostname)
    if uri.scheme != "rtsp" or uri.username or uri.password or uri.fragment or ip.is_unspecified or ip.is_multicast:
        raise ValueError()
    if uri.port is not None and not 1 <= uri.port <= 65535:
        raise ValueError()
    utc = []
    for k in ("from","to"):
        if not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z", cfg[k]):
            raise ValueError()
        utc.append(datetime.strptime(cfg[k],"%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc))
    seconds=(utc[1]-utc[0]).total_seconds()
    if not 1 <= seconds <= 3600:
        raise ValueError()
    window="clock="+"-".join(t.strftime("%Y%m%dT%H%M%SZ") for t in utc)
    return cfg, window.encode(), seconds

def controlled(replay, args):
    # Only this inherited descriptor may carry bounded protocol acknowledgements.
    # Keep native diagnostics, URIs and credential-bearing exceptions out of both pipes.
    output = os.dup(2)
    with open(os.devnull, "wb", buffering=0) as null:
        os.dup2(null.fileno(), 2)
    try:
        replay(*args, output).run()
        return 0
    except Exception:
        return 12
    finally:
        os.close(output)


def main():
    replay = None
    if (sys.argv[1:] == ["--control-stdio-v1"] and
            all(Path(__file__).with_name(name).is_file() for name in ("profile_g_control.py", "profile_g_rtsp.py"))):
        try:
            from profile_g_control import Replay as replay
        except (ImportError, AttributeError, OSError):
            pass  # The legacy one-shot pipeline also works without the optional controller.
    if replay:
        os.write(2, b"PROFILE-G/1\n")
        raw = sys.stdin.buffer.readline(8193)
        if raw.endswith(b"\n"):
            return controlled(replay, request(raw[:-1]))
    else:
        raw = sys.stdin.buffer.read(8193)
    config, window, seconds = request(raw)
    gst=C.CDLL("libgstreamer-1.0.so.0")
    rtsp=C.CDLL("libgstrtsp-1.0.so.0")
    obj=C.CDLL("libgobject-2.0.so.0")
    P=C.c_void_p; S=C.c_char_p; I=C.c_int
    def sig(lib,name,result,args):
        f=getattr(lib,name); f.restype=result; f.argtypes=args; return f
    init=sig(gst,"gst_init",None,[P,P])
    parse=sig(gst,"gst_parse_launch",P,[S,C.POINTER(P)])
    get=sig(gst,"gst_bin_get_by_name",P,[P,S])
    change_state=sig(gst,"gst_element_set_state",I,[P,I])
    get_bus=sig(gst,"gst_element_get_bus",P,[P])
    poll=sig(gst,"gst_bus_timed_pop_filtered",P,[P,C.c_uint64,I])
    stop_pipeline=sig(gst,"gst_event_new_eos",P,[])
    send_event=sig(gst,"gst_element_send_event",I,[P,P])
    unref=sig(gst,"gst_object_unref",None,[P])
    msg_unref=sig(gst,"gst_message_unref",None,[P])
    message_read=sig(rtsp,"gst_rtsp_message_parse_request",I,[P,C.POINTER(I),C.POINTER(S),C.POINTER(I)])
    method=sig(rtsp,"gst_rtsp_method_as_text",S,[I])
    remove=sig(rtsp,"gst_rtsp_message_remove_header_by_name",I,[P,S,I])
    add=sig(rtsp,"gst_rtsp_message_add_header_by_name",I,[P,S,S])
    set_property=sig(obj,"g_object_set",None,[P,S])
    Hook=C.CFUNCTYPE(I,P,P,P)
    connect=sig(obj,"g_signal_connect_data",C.c_ulong,[P,S,Hook,P,P,I])

    # GStreamer writes diagnostics via GLib on stderr. Suppress raw URLs and
    # credentials; expose only a single fixed failure category from this worker.
    try:
        actual_stderr=os.dup(2)
        with open(os.devnull,"wb",buffering=0) as null:
            os.dup2(null.fileno(),2)
        disabled=lambda: os.close(actual_stderr)
        emit_error=lambda: os.write(actual_stderr,b"profile-g worker: media error\n")
    except OSError:
        disabled=lambda: None
        emit_error=lambda: None
    allowed=urlsplit(config["uri"])
    sent_play=False
    stopping=False
    @Hook
    def on_request(_src, message, _data):
        nonlocal sent_play
        command=I(); uri=S(); version=I()
        if message_read(message,C.byref(command),C.byref(uri),C.byref(version))!=0: return 1
        name=method(command.value)
        try:
            target=uri.value.decode("ascii")
            if target != "*" or name != b"OPTIONS":
                peer=urlsplit(target)
                if (peer.scheme,peer.hostname,peer.port or 554)!=(allowed.scheme,allowed.hostname,allowed.port or 554):
                    return 0
                if peer.username or peer.password or peer.fragment:
                    return 0
        except (UnicodeError,ValueError,AttributeError):
            return 0
        if stopping and name == b"PAUSE":
            return 0
        if name in (b"SETUP",b"PLAY"):
            remove(message,b"Require",-1)
            if add(message,b"Require",b"onvif-replay")!=0: return 0
        if name==b"PLAY":
            remove(message,b"Range",-1)
            if add(message,b"Range",window)!=0: return 0
            sent_play=True
        return 1

    def stop(*_):
        nonlocal stopping
        stopping=True
    signal.signal(signal.SIGTERM,stop)
    signal.signal(signal.SIGINT,stop)
    init(None,None)
    error=P()
    fixed=(b"rtspsrc name=src onvif-mode=true protocols=tcp tcp-timeout=4000000 "
           b"! application/x-rtp,media=video,encoding-name=H264 ! rtph264depay ! h264parse "
           b"! flvmux streamable=true ! fdsink fd=1 sync=false")
    pipeline=parse(fixed,C.byref(error))
    if not pipeline or error.value:
        if pipeline: unref(pipeline)
        emit_error(); disabled(); return 12
    src=get(pipeline,b"src")
    bus=get_bus(pipeline)
    rc=0
    try:
        if not src or not bus: raise RuntimeError()
        for key,value in [(b"location",config["uri"]),(b"user-id",config.get("username","")),(b"user-pw",config.get("password",""))]:
            if value: set_property(src,key,S(value.encode()),P())
        connect(src,b"before-send",on_request,None,None,0)
        if change_state(pipeline,4)==0: raise RuntimeError()
        # Start is bounded independently of a valid, but lengthy, archive range.
        begin=time.monotonic()
        while not stopping and time.monotonic()-begin < (seconds+6 if sent_play else 6):
            m=poll(bus,100_000_000,2) # ERROR
            if m:
                msg_unref(m)
                rc=12
                break
        if not sent_play: rc=14
        if not stopping:
            send_event(pipeline,stop_pipeline())
    except Exception:
        rc=12
    finally:
        change_state(pipeline,1)
        if src: unref(src)
        if bus: unref(bus)
        unref(pipeline)
        if rc: emit_error()
        disabled()
    return rc

if __name__=="__main__":
    try:
        sys.exit(main())
    except (ValueError,TypeError,KeyError,OSError):
        print("profile-g worker: invalid request or unavailable runtime",file=sys.stderr)
        sys.exit(11)
