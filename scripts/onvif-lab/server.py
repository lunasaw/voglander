#!/usr/bin/env python3
"""An explicitly local virtual ONVIF camera exposing Media1 SOAP and WS-Discovery."""
import argparse
import base64
import binascii
import hmac
import ipaddress
import json
import os
import signal
import socket
import threading
import time
import uuid
import xml.etree.ElementTree as ET
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from protocol import (
    DEVICE, DIGEST, DISCOVERY, DISCOVERY11, LIMIT, MEDIA, MULTICAST, SCHEMA, SOAP, WSA, WSA10, WSSE, WSU,
    append, checked_url, digest, envelope, local_only, parse, q, serialize, value,
)

DEVICE_PATH = "/onvif/device_service"
MEDIA_PATH = "/onvif/media_service"


class Authentication:
    def __init__(self, username, password):
        self.username, self.password = username, password
        self.nonces = {}
        self.lock = threading.Lock()

    def accepts(self, root):
        if self.username is None:
            return True
        token = root.find(f"{q(SOAP, 'Header')}/{q(WSSE, 'Security')}/{q(WSSE, 'UsernameToken')}")
        if token is None or not hmac.compare_digest(value(token, WSSE, "Username").encode(), self.username.encode()):
            return False
        password = token.find(q(WSSE, "Password"))
        if password is None or password.get("Type") != DIGEST:
            return False
        created = value(token, WSU, "Created")
        try:
            nonce = base64.b64decode(value(token, WSSE, "Nonce"), validate=True)
            stamp = datetime.fromisoformat(created.replace("Z", "+00:00"))
            if stamp.tzinfo is None:
                return False
            skew = abs(time.time() - stamp.timestamp())
        except (ValueError, binascii.Error, OverflowError):
            return False
        if not 12 <= len(nonce) <= 64 or skew > 120 or not hmac.compare_digest(
            (password.text or "").encode(), digest(nonce, created, self.password).encode()
        ):
            return False
        with self.lock:
            now = time.monotonic()
            self.nonces = {n: expires for n, expires in self.nonces.items() if expires > now}
            if nonce in self.nonces or len(self.nonces) >= 2048:
                return False
            self.nonces[nonce] = now + 240
        return True


class Camera:
    def __init__(self, args):
        self.id = f"urn:uuid:{uuid.uuid4()}"
        self.name = args.name
        self.profiles = {
            "main": {"name": "Main", "uri": args.main_rtsp, "width": 640, "height": 360, "fps": 15},
            "sub": {"name": "Sub", "uri": args.sub_rtsp, "width": 320, "height": 180, "fps": 10},
        }
        self.auth = Authentication(args.username, os.getenv("ONVIF_LAB_PASSWORD"))
        self.base = ""
        self.events = threading.Lock()

    def emit(self, **data):
        with self.events:
            print(json.dumps(data, ensure_ascii=False), flush=True)

    @property
    def endpoint(self):
        return self.base + DEVICE_PATH

    @property
    def media(self):
        return self.base + MEDIA_PATH

    def dispatch(self, path, operation):
        root, _, body = envelope()
        if path == DEVICE_PATH and operation.tag == q(DEVICE, "GetDeviceInformation"):
            out = append(body, DEVICE, "GetDeviceInformationResponse")
            for tag, val in (("Manufacturer", "Voglander Lab"), ("Model", self.name), ("FirmwareVersion", "1.0"),
                             ("SerialNumber", self.id[-12:]), ("HardwareId", "ONVIF-MEDIA1-LAB")):
                append(out, DEVICE, tag, val)
        elif path == DEVICE_PATH and operation.tag == q(DEVICE, "GetServices"):
            out = append(body, DEVICE, "GetServicesResponse")
            for ns, addr in ((DEVICE, self.endpoint), (MEDIA, self.media)):
                service = append(out, DEVICE, "Service")
                append(service, DEVICE, "Namespace", ns)
                append(service, DEVICE, "XAddr", addr)
                version = append(service, DEVICE, "Version")
                append(version, SCHEMA, "Major", "2")
                append(version, SCHEMA, "Minor", "0")
        elif path == DEVICE_PATH and operation.tag == q(DEVICE, "GetCapabilities"):
            out = append(body, DEVICE, "GetCapabilitiesResponse")
            capabilities = append(out, DEVICE, "Capabilities")
            append(append(capabilities, SCHEMA, "Media"), SCHEMA, "XAddr", self.media)
        elif path == MEDIA_PATH and operation.tag == q(MEDIA, "GetProfiles"):
            out = append(body, MEDIA, "GetProfilesResponse")
            for token, profile in self.profiles.items():
                config = append(out, MEDIA, "Profiles", token=token, fixed="true")
                append(config, SCHEMA, "Name", profile["name"])
                encoder = append(config, SCHEMA, "VideoEncoderConfiguration", token=f"encoder-{token}")
                append(encoder, SCHEMA, "Name", f"{profile['name']} H.264")
                append(encoder, SCHEMA, "UseCount", "1")
                append(encoder, SCHEMA, "Encoding", "H264")
                resolution = append(encoder, SCHEMA, "Resolution")
                append(resolution, SCHEMA, "Width", str(profile["width"]))
                append(resolution, SCHEMA, "Height", str(profile["height"]))
                append(encoder, SCHEMA, "Quality", "5")
                append(append(encoder, SCHEMA, "RateControl"), SCHEMA, "FrameRateLimit", str(profile["fps"]))
        elif path == MEDIA_PATH and operation.tag == q(MEDIA, "GetStreamUri"):
            profile = self.profiles.get(value(operation, MEDIA, "ProfileToken"))
            if profile is None:
                return self.fault("Unknown profile", "Sender", 400)
            out = append(body, MEDIA, "GetStreamUriResponse")
            uri = append(out, MEDIA, "MediaUri")
            append(uri, SCHEMA, "Uri", profile["uri"])
            append(uri, SCHEMA, "InvalidAfterConnect", "false")
            append(uri, SCHEMA, "InvalidAfterReboot", "false")
            append(uri, SCHEMA, "Timeout", "PT60S")
        else:
            return self.fault("Operation not supported by this lab", "Sender", 400)
        return 200, serialize(root)

    @staticmethod
    def fault(reason, code, status):
        root, _, body = envelope()
        fault = append(body, SOAP, "Fault")
        append(append(fault, SOAP, "Code"), SOAP, "Value", f"s:{code}")
        text = append(append(fault, SOAP, "Reason"), SOAP, "Text", reason)
        text.set("{http://www.w3.org/XML/1998/namespace}lang", "en")
        return status, serialize(root)

    def probe(self, payload):
        root = parse(payload)
        header = root.find(q(SOAP, "Header"))
        body = root.find(q(SOAP, "Body"))
        if root.tag != q(SOAP, "Envelope") or header is None or body is None or len(body) != 1:
            return None
        probe = body[0]
        ns = probe.tag.split("}")[0][1:]
        if ns not in (DISCOVERY, DISCOVERY11) or probe.tag != q(ns, "Probe"):
            return None
        addressing = WSA if ns == DISCOVERY else WSA10
        message_id = value(header, addressing, "MessageID")
        if not message_id or len(message_id) > 100 or value(header, addressing, "Action") != ns + "/Probe":
            return None
        types = value(probe, ns, "Types").split()
        if types and not any(t.split(":")[-1] in ("NetworkVideoTransmitter", "Device") for t in types):
            return None
        if value(probe, ns, "Scopes").strip():
            return None  # scope filtering is not advertised by the fixture
        response, response_head, response_body = envelope()
        append(response_head, addressing, "MessageID", f"urn:uuid:{uuid.uuid4()}")
        append(response_head, addressing, "RelatesTo", message_id)
        append(response_head, addressing, "Action", ns + "/ProbeMatches")
        match = append(append(response_body, ns, "ProbeMatches"), ns, "ProbeMatch")
        append(append(match, addressing, "EndpointReference"), addressing, "Address", self.id)
        match.set("xmlns:dn", "http://www.onvif.org/ver10/network/wsdl")
        append(match, ns, "Types", "dn:NetworkVideoTransmitter")
        append(match, ns, "Scopes", ("onvif://www.onvif.org/type/NetworkVideoTransmitter "
                                   "onvif://www.onvif.org/name/Voglander-Lab "
                                   "onvif://www.onvif.org/hardware/ONVIF-MEDIA1-LAB"))
        append(match, ns, "XAddrs", self.endpoint)
        append(match, ns, "MetadataVersion", "1")
        return serialize(response)


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        self.request.settimeout(4)
        super().setup()

    def do_POST(self):
        camera = self.server.camera
        operation = "Invalid"
        try:
            if self.path not in (DEVICE_PATH, MEDIA_PATH):
                self.send_error(404)
                return
            size = int(self.headers["Content-Length"] or "0")
            if not 1 <= size <= LIMIT or self.headers.get("Transfer-Encoding"):
                self.send_error(413)
                return
            root = parse(self.rfile.read(size))
            body = root.find(q(SOAP, "Body"))
            if root.tag != q(SOAP, "Envelope") or body is None or len(body) != 1:
                raise ValueError("malformed SOAP envelope")
            candidate = body[0].tag.rsplit("}", 1)[-1]
            if candidate in {"GetDeviceInformation", "GetServices", "GetCapabilities", "GetProfiles", "GetStreamUri"}:
                operation = candidate
            else:
                operation = "Unsupported"
            if camera.auth.accepts(root):
                status, data = camera.dispatch(self.path, body[0])
            else:
                status, data = camera.fault("NotAuthorized", "Sender", 401)
        except (ValueError, ET.ParseError):
            status, data = camera.fault("Invalid SOAP request", "Sender", 400)
        camera.emit(event="soap", operation=operation, success=status == 200, status=status)
        self.send_response(status)
        self.send_header("Content-Type", "application/soap+xml; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *_):
        pass


def receive_probes(sock, camera, stop):
    sock.settimeout(.25)
    while not stop.is_set():
        try:
            payload, peer = sock.recvfrom(8192)
            if not ipaddress.IPv4Address(peer[0]).is_loopback:
                local_only(peer[0])
            reply = camera.probe(payload)
            if reply:
                sock.sendto(reply, peer)
                camera.emit(event="discovery", operation="ProbeMatches", success=True)
        except (TimeoutError, ValueError, ET.ParseError):
            continue
        except OSError:
            if stop.is_set():
                break
            raise


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--bind", default="127.0.0.1")
    cli.add_argument("--http-port", type=int, default=0)
    cli.add_argument("--discovery-port", type=int, default=0)
    cli.add_argument("--multicast", action="store_true", help="only on an explicitly isolated interface; binds UDP 3702")
    cli.add_argument("--name", default="Synthetic Camera")
    cli.add_argument("--username", help="require WS-Security digest; password supplied via ONVIF_LAB_PASSWORD")
    cli.add_argument("--main-rtsp", required=True)
    cli.add_argument("--sub-rtsp", required=True)
    args = cli.parse_args()
    try:
        args.bind = local_only(args.bind)
        for raw in (args.main_rtsp, args.sub_rtsp):
            checked_url(raw, "rtsp", args.bind)
        if args.username is not None and (not args.username or not os.getenv("ONVIF_LAB_PASSWORD")):
            raise ValueError("username and ONVIF_LAB_PASSWORD must both be set")
        if any(not 0 <= p <= 65535 for p in (args.http_port, args.discovery_port)):
            raise ValueError("ports must be in 0..65535")
        if args.multicast and (ipaddress.IPv4Address(args.bind).is_loopback or args.discovery_port not in (0, 3702)):
            raise ValueError("multicast needs an explicit isolated private interface and UDP 3702")
    except ValueError as exc:
        cli.error(str(exc))
    camera = Camera(args)
    stop = threading.Event()
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    with ThreadingHTTPServer((args.bind, args.http_port), Handler) as http, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        http.camera = camera
        camera.base = f"http://{args.bind}:{http.server_port}"
        if args.multicast:
            udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            udp.bind((MULTICAST, 3702))
            udp.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, socket.inet_aton(MULTICAST) + socket.inet_aton(args.bind))
            udp.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(args.bind))
        else:
            udp.bind((args.bind, args.discovery_port))
        jobs = [threading.Thread(target=http.serve_forever, daemon=True),
                threading.Thread(target=receive_probes, args=(udp, camera, stop), daemon=True)]
        for job in jobs:
            job.start()
        camera.emit(event="ready", endpoint=camera.endpoint,
                    discovery={"host": MULTICAST if args.multicast else args.bind, "port": udp.getsockname()[1]},
                    profiles=list(camera.profiles))
        stop.wait()
        http.shutdown()
        for job in jobs:
            job.join(timeout=2)


if __name__ == "__main__":
    main()
