#!/usr/bin/env python3
"""Mutually authenticated, generation-scoped control of one foreground MediaServer."""
import argparse
import hashlib
import hmac
import http.server
import ipaddress
import json
import os
from pathlib import Path
import re
import signal
import ssl
import threading
import time
import urllib.parse
import uuid

from owned_zlm import Media, OwnedZlm, Unknown

BASIC = {'op', 'site', 'node', 'nonce', 'issuedMs'}
BINDING = {'generation', 'attempt', 'owner', 'role', 'app', 'stream'}
SOURCE = {'uri', 'username', 'password', 'from', 'to', 'ssrc', 'address', 'port'}
SAFE_NAME = re.compile('[A-Za-z0-9][A-Za-z0-9_.-]{0,127}')
WINDOW_MS = 10_000
MAX_NONCES = 4096
MAX_ATTEMPTS = 100_000


class RequestError(ValueError):
    """Reject the command without touching the node."""


def require(ok):
    if not ok:
        raise RequestError()


def check_uuid(value):
    require(isinstance(value, str))
    try:
        require(str(uuid.UUID(value)) == value)
    except ValueError as exc:
        raise RequestError() from exc


def check_source(req):
    for key in SOURCE - {'port'}:
        value = req[key]
        require(isinstance(value, str) and len(value) <= 2048 and all(c.isprintable() for c in value))
    require(type(req['port']) is int and 1024 <= req['port'] <= 65535)
    require(re.fullmatch('[0-9]{10}', req['ssrc']))
    require(bool(req['from']) == bool(req['to']))
    # The authenticated site applies camera enrolment and SIP destination policy.
    # Never treat the media URL as a control endpoint or allow credentials in it.
    try:
        target = ipaddress.IPv4Address(req['address'])
        uri = urllib.parse.urlsplit(req['uri'])
        origin = ipaddress.IPv4Address(uri.hostname)
        require(all(0 < ip.packed[0] < 224 and not ip.is_link_local for ip in (target, origin)))
        require(uri.scheme == 'rtsp' and uri.username is None and uri.password is None and not uri.fragment)
        require(uri.port is None or 1 <= uri.port <= 65535)
    except (ValueError, TypeError) as exc:
        raise RequestError() from exc


class Fence:
    """Keep tombstones for the entire life of this exact child, including uncertain starts."""

    def __init__(self, node, site, name, role):
        require(SAFE_NAME.fullmatch(site) and re.fullmatch('[A-Za-z0-9_.:-]{1,128}', name))
        require(role in ('UPPER', 'LOWER'))
        self.node, self.site, self.name, self.role = node, site, name, role
        self.guard = threading.Lock()
        self.attempts = {}
        self.streams = set()
        self.nonces = {}
        self.clock = 0

    def handle(self, req):
        with self.guard:
            require(type(req) is dict and BASIC <= req.keys())
            require(req['site'] == self.site and req['node'] == self.name)
            op = req['op']
            require(op in ('identity', 'stop', 'proof', 'open' if self.role == 'UPPER' else 'start'))
            expected = BASIC if op == 'identity' else BASIC | BINDING
            require(req.keys() == (expected | SOURCE if op == 'start' else expected))
            self._accept_nonce(req)
            self.node.verify()
            status, port = 'READY', 0
            if op != 'identity':
                status, port = self._command(op, req)
            return dict(site=self.site, node=self.name, nonce=req['nonce'], generation=self.node.generation,
                        status=status, port=port)

    def _accept_nonce(self, req):
        nonce, issued = req['nonce'], req['issuedMs']
        check_uuid(nonce)
        now = time.time_ns() // 1_000_000
        # Never revive expired challenges after a local clock rollback.
        require(now >= self.clock and type(issued) is int and -1000 <= now - issued <= WINDOW_MS)
        self.clock = now
        self.nonces = {k: v for k, v in self.nonces.items() if v >= now}
        require(nonce not in self.nonces and len(self.nonces) < MAX_NONCES)
        self.nonces[nonce] = issued + WINDOW_MS

    def _command(self, op, req):
        require(req['role'] == self.role and req['generation'] == self.node.generation)
        check_uuid(req['owner'])
        check_uuid(req['attempt'])
        upper = self.role == 'UPPER'
        require(req['app'] == ('rtp' if upper else 'managed'))
        require(isinstance(req['stream'], str) and
                re.fullmatch(('gb_managed_' if upper else '') + '[0-9a-f]{32}', req['stream']))
        binding = {k: req[k] for k in BINDING}
        attempt = self.attempts.get(req['attempt'])
        if op in ('open', 'start'):
            if not upper:
                check_source(req)
            require(req['attempt'] not in self.attempts and req['stream'] not in self.streams
                    and len(self.attempts) < MAX_ATTEMPTS)
            attempt = Media(binding)
            self.attempts[req['attempt']] = attempt
            self.streams.add(req['stream'])
            # Commit the slot first. If a start acknowledgement is lost, a delayed
            # ZLM action may still arrive. Never issue terminal evidence in that case.
            port = self.node.open(attempt) if upper else self.node.start(attempt, req)
            attempt.started = True
            return 'PRESENT', port
        if attempt is None and op == 'stop' and len(self.attempts) < MAX_ATTEMPTS:
            # A cancellation may beat a delayed open. Seal its attempt even when
            # no start slot exists, but never assert absence for an unseen leg.
            self.attempts[req['attempt']] = None
        require(attempt is not None and attempt.binding == binding)
        if op == 'stop' and not attempt.stopped:
            attempt.closing = True
            self.node.stop(attempt)
            attempt.stopped = True
        if not attempt.started or (attempt.closing and not attempt.stopped):
            return 'UNKNOWN', 0
        if not attempt.stopped and not self.node.present(attempt):
            return 'UNKNOWN', 0
        if attempt.stopped and self.node.absent(attempt):
            return 'TERMINAL_ABSENT', 0
        return 'PRESENT', 0


def unique_fields(pairs):
    obj = dict(pairs)
    require(len(pairs) == len(obj))
    return obj


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass  # No request bodies, paths, credentials or media URLs in logs.

    def do_POST(self):
        leaf = self.connection.getpeercert(binary_form=True)
        if not leaf or not hmac.compare_digest(hashlib.sha256(leaf).digest(), self.server.pin):
            return self.reply(403)
        if self.path != '/v1/media':
            return self.reply(404)
        try:
            lengths = self.headers.get_all('Content-Length', [])
            require(len(lengths) == 1 and 'Transfer-Encoding' not in self.headers)
            require(self.headers.get_content_type() == 'application/json')
            length = int(lengths[0])
            require(0 < length <= 16384)
            raw = self.rfile.read(length)
            require(len(raw) == length)
            obj = json.loads(raw.decode('utf-8'), object_pairs_hook=unique_fields)
        except (ValueError, OSError, RecursionError):
            return self.reply(400)
        try:
            result = self.server.fence.handle(obj)
        except RequestError:
            return self.reply(409)
        except Exception:
            return self.reply(503)
        self.reply(200, result)

    def reply(self, status, body=None):
        raw = json.dumps(body or {'status': 'UNKNOWN'}, separators=(',', ':')).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(raw)


class Server(http.server.HTTPServer):
    """One command at a time. Set the deadline before the TLS handshake."""
    def get_request(self):
        conn, peer = super().get_request()
        conn.settimeout(2)
        try:
            return self.context.wrap_socket(conn, server_side=True), peer
        except Exception:
            conn.close()
            raise

    def handle_error(self, *_):
        pass


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for flag in ('zlm-bin', 'config', 'cert', 'key', 'ca'):
        p.add_argument('--' + flag, required=True, type=Path)
    p.add_argument('--archive-worker', type=Path)
    p.add_argument('--site', required=True)
    p.add_argument('--node', required=True)
    p.add_argument('--role', choices=['UPPER', 'LOWER'], required=True)
    p.add_argument('--bind', default='127.0.0.1')
    p.add_argument('--port', required=True, type=int)
    p.add_argument('--client-pin', required=True)
    args = p.parse_args()
    require(re.fullmatch('[0-9a-f]{64}', args.client_pin) and 1024 <= args.port <= 65535)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(args.cert, args.key)
    tls.load_verify_locations(cafile=args.ca)
    tls.verify_mode = ssl.CERT_REQUIRED
    os.umask(0o077)
    stop = threading.Event()
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, lambda *_: stop.set())
    with Server((args.bind, args.port), Handler) as server:
        server.context = tls
        server.pin = bytes.fromhex(args.client_pin)
        server.timeout = .5
        with OwnedZlm(args.zlm_bin, args.config, args.node, args.archive_worker) as node:
            server.fence = Fence(node, args.site, args.node, args.role)
            while not stop.is_set():
                if not node.alive():
                    raise Unknown()
                server.handle_request()


if __name__ == '__main__':
    try:
        main()
    except Exception:
        raise SystemExit('Managed media unavailable. Check private configuration and child identity.') from None
