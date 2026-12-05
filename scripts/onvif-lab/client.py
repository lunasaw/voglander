#!/usr/bin/env python3
"""Independent ONVIF Media1 lab client for discovery, profiles and URI resolution."""
import argparse
import http.client
import json
import os
import socket
import sys
import time
import uuid
import xml.etree.ElementTree as ET

from protocol import (
    DEVICE, DISCOVERY, LIMIT, MEDIA, MULTICAST, SCHEMA, SOAP, WSA,
    append, checked_url, envelope, local_only, parse, q, security, serialize, value,
)


class DeviceError(Exception):
    pass


def call(endpoint, namespace, operation, auth, body=None):
    root, header, contents = envelope()
    security(header, *auth)
    command = append(contents, namespace, operation)
    if body:
        body(command)
    path = endpoint.path + ("?" + endpoint.query if endpoint.query else "")
    connection = http.client.HTTPConnection(endpoint.hostname, endpoint.port or 80, timeout=4)
    try:
        connection.request("POST", path, body=serialize(root), headers={
            "Content-Type": f'application/soap+xml; charset=utf-8; action="{namespace}/{operation}"',
            "Cache-Control": "no-store",
        })
        response = connection.getresponse()
        payload = response.read(LIMIT + 1)
    finally:
        connection.close()
    if response.status in (401, 403):
        raise DeviceError(f"{operation}: device authentication rejected")
    if response.status != 200:
        raise DeviceError(f"{operation}: HTTP {response.status}")
    try:
        result = parse(payload).find(f"{q(SOAP, 'Body')}/{q(namespace, operation + 'Response')}")
    except (ValueError, ET.ParseError):
        raise DeviceError(f"{operation}: invalid SOAP response") from None
    if result is None:
        raise DeviceError(f"{operation}: response missing")
    return result


def inspect_device(endpoint, auth, token=None):
    info = call(endpoint, DEVICE, "GetDeviceInformation", auth)
    services = call(endpoint, DEVICE, "GetServices", auth,
                    lambda op: append(op, DEVICE, "IncludeCapability", "false"))
    media = next((value(service, DEVICE, "XAddr") for service in services.findall(q(DEVICE, "Service"))
                  if value(service, DEVICE, "Namespace") == MEDIA), None)
    if not media:
        raise DeviceError("Device did not advertise ONVIF Media1")
    media_endpoint = checked_url(media, "http", endpoint.hostname)
    listing = call(media_endpoint, MEDIA, "GetProfiles", auth)
    results = []
    for profile in listing.findall(q(MEDIA, "Profiles"))[:64]:
        key = profile.get("token")
        if not key or (token is not None and key != token):
            continue
        enc = profile.find(q(SCHEMA, "VideoEncoderConfiguration"))
        res = enc.find(q(SCHEMA, "Resolution")) if enc is not None else None

        def args(op):
            setup = append(op, MEDIA, "StreamSetup")
            append(setup, SCHEMA, "Stream", "RTP-Unicast")
            append(append(setup, SCHEMA, "Transport"), SCHEMA, "Protocol", "RTSP")
            append(op, MEDIA, "ProfileToken", key)

        uri_output = call(media_endpoint, MEDIA, "GetStreamUri", auth, args)
        uri = value(uri_output.find(q(MEDIA, "MediaUri")), SCHEMA, "Uri")
        checked_url(uri, "rtsp", endpoint.hostname)
        results.append({"token": key, "name": value(profile, SCHEMA, "Name"), "encoding": value(enc, SCHEMA, "Encoding"),
                        "width": value(res, SCHEMA, "Width"), "height": value(res, SCHEMA, "Height"),
                        "uri": uri.split("?", 1)[0], "queryHidden": "?" in uri})
    if not results:
        raise DeviceError("No matching Media1 profiles")
    return {"device": {key: value(info, DEVICE, key) for key in
                       ("Manufacturer", "Model", "FirmwareVersion", "SerialNumber", "HardwareId")},
            "profiles": results}


def discover(host, port, interface, timeout):
    root, header, body = envelope()
    msg = f"urn:uuid:{uuid.uuid4()}"
    append(header, WSA, "MessageID", msg)
    append(header, WSA, "To", "urn:schemas-xmlsoap-org:ws:2005:04:discovery")
    append(header, WSA, "Action", DISCOVERY + "/Probe")
    probe = append(body, DISCOVERY, "Probe")
    probe.set("xmlns:dn", "http://www.onvif.org/ver10/network/wsdl")
    append(probe, DISCOVERY, "Types", "dn:NetworkVideoTransmitter")
    results = {}
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        if host == MULTICAST:
            sock.bind((interface, 0))
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(interface))
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 1)
        sock.sendto(serialize(root), (host, port))
        timeout_at = time.monotonic() + timeout
        while (remaining := timeout_at - time.monotonic()) > 0:
            sock.settimeout(remaining)
            try:
                payload, peer = sock.recvfrom(8192)
            except TimeoutError:
                break
            if host != MULTICAST and peer != (host, port):
                continue
            try:
                response = parse(payload)
                head = response.find(q(SOAP, "Header"))
                if value(head, WSA, "RelatesTo") != msg or value(head, WSA, "Action") != DISCOVERY + "/ProbeMatches":
                    continue
                matches = response.findall(f"{q(SOAP, 'Body')}/{q(DISCOVERY, 'ProbeMatches')}/{q(DISCOVERY, 'ProbeMatch')}")
                for match in matches:
                    for url in value(match, DISCOVERY, "XAddrs").split():
                        checked_url(url, "http", peer[0])
                        endpoint = value(match.find(q(WSA, "EndpointReference")), WSA, "Address")
                        results.setdefault(url, {"endpoint": url, "id": endpoint})
                        if len(results) >= 32:
                            return {"devices": list(results.values()), "truncated": True}
            except (ValueError, ET.ParseError):
                continue
    return {"devices": list(results.values())}


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="action", required=True)
    search = sub.add_parser("discover")
    search.add_argument("--host", default="127.0.0.1")
    search.add_argument("--port", type=int, default=3702)
    search.add_argument("--interface", help="explicit isolated local IPv4 address (multicast only)")
    search.add_argument("--timeout", type=float, default=1)
    inspect = sub.add_parser("inspect")
    inspect.add_argument("--endpoint", required=True)
    inspect.add_argument("--profile", help="resolve only the selected token")
    inspect.add_argument("--username", help="WS-Security user; password via ONVIF_LAB_PASSWORD")
    args = cli.parse_args()
    try:
        if args.action == "discover":
            host = args.host if args.host == MULTICAST else local_only(args.host)
            interface = local_only(args.interface) if args.interface else None
            if host == MULTICAST and (not interface or args.port != 3702):
                raise ValueError("multicast needs an explicit isolated interface and UDP 3702")
            if not 1 <= args.port <= 65535 or not 0.1 <= args.timeout <= 5:
                raise ValueError("invalid port or timeout")
            output = discover(host, args.port, interface, args.timeout)
        else:
            password = os.getenv("ONVIF_LAB_PASSWORD")
            if args.username is not None and (not args.username or not password):
                raise ValueError("username and ONVIF_LAB_PASSWORD must both be set")
            output = inspect_device(checked_url(args.endpoint, "http"), (args.username, password), args.profile)
        print(json.dumps(output, ensure_ascii=False))
        return 0
    except (DeviceError, ValueError, OSError, http.client.HTTPException) as exc:
        # HTTP/OS exception text can contain device-controlled details; output only controlled errors.
        error = str(exc) if isinstance(exc, (DeviceError, ValueError)) else "ONVIF lab connection failed"
        print(json.dumps({"error": error}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
