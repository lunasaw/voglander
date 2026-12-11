"""Opt-in Linux loopback experiment: only attest the owned ZLM child, never media."""
import hashlib
import hmac
import http.client
import http.server
import json
import os
from pathlib import Path
import re
import secrets
import select
import socket
import ssl
import subprocess
import threading
import time
import urllib.parse

LOOPBACK = '127.0.0.1'
SAFE = re.compile(r'[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}')
HEX = re.compile(r'[0-9a-f]{64}')
TCP4 = '0100007F'
LIMIT = 96 * 1024

def loopback_port():
    with socket.socket() as s:
        s.bind((LOOPBACK, 0))
        port = s.getsockname()[1]
        if port in (18080, 18949):
            raise RuntimeError('Reserved host port')
        return port


class Supervisor:
    """No host mounts: inspect only direct child descriptors and its own TCP namespace."""

    def __init__(self, binary, work, node, client, client_pin, ssl_context, media_port=None):
        if not SAFE.fullmatch(node) or not SAFE.fullmatch(client) or not HEX.fullmatch(client_pin):
            raise ValueError('Explicit node, client and pinned leaf certificate required')
        if ssl_context.verify_mode != ssl.CERT_REQUIRED:
            raise ValueError('Mutual TLS required')
        self.node, self.client, self.pin = node, client, bytes.fromhex(client_pin)
        self.binary, self.work = Path(binary).resolve(), Path(work).resolve()
        if self.work.stat().st_uid != os.geteuid() or self.work.stat().st_mode & 0o077:
            raise ValueError('Private work directory required')
        self.port = loopback_port() if media_port is None else media_port
        if self.port in (18080, 18949) or not 1024 <= self.port <= 65535:
            raise ValueError('Unsafe port')
        self.secret = secrets.token_hex(24)
        self.guard = threading.Lock()
        self.child = None
        self.pidfd = None
        self.generation = None
        self.nonces = {}
        service = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                leaf = self.connection.getpeercert(binary_form=True)
                if not leaf or not hmac.compare_digest(hashlib.sha256(leaf).digest(), service.pin):
                    return self.reply(403, {'result': 'UNKNOWN'})
                if self.path != '/internal/node-generation/v1/identity':
                    return self.reply(404, {'result': 'UNKNOWN'})
                try:
                    n = int(self.headers.get('Content-Length', '0'))
                    if not 0 < n <= 384 or self.headers.get('Transfer-Encoding'):
                        raise ValueError
                    self.connection.settimeout(2)
                    req = json.loads(self.rfile.read(n))
                    if type(req) is not dict or set(req) != {'node', 'client', 'nonce', 'issued_ms'}:
                        raise ValueError
                    nonce = req['nonce']
                    if not isinstance(nonce, str) or not HEX.fullmatch(nonce) or type(req['issued_ms']) is not int:
                        raise ValueError
                except (ValueError, TimeoutError):
                    return self.reply(400, {'result': 'UNKNOWN'})
                if req['node'] != service.node or req['client'] != service.client:
                    return self.reply(403, {'result': 'UNKNOWN'})
                status, body = service.identity(nonce, req['issued_ms'])
                return self.reply(status, body)

            def reply(self, status, body):
                raw = json.dumps(body,separators=(',',':')).encode()
                self.send_response(status)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Cache-Control', 'no-store')
                self.send_header('Content-Length', str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def log_message(self, *args):
                pass

        self.api = http.server.ThreadingHTTPServer((LOOPBACK, 0), Handler)
        self.api.socket = ssl_context.wrap_socket(self.api.socket, server_side=True)
        self.thread = threading.Thread(target=self.api.serve_forever, daemon=True)
        self.thread.start()

    def start(self):
        with self.guard:
            if self.child is not None:
                raise RuntimeError('Stop the former child first')
            cfg = self.work / 'child.ini'
            # Secret out of argv, owner-only on shared systems. All unrelated listeners disabled.
            fd = os.open(cfg, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, 'w') as file:
                file.write(f'''[api]
secret={self.secret}
apiDebug=0
[general]
listen_ip={LOOPBACK}
mediaServerId={self.node}
[http]
port={self.port}
sslport=0
[rtsp]
port=0
sslport=0
[rtmp]
port=0
sslport=0
[rtc]
port=0
tcpPort=0
[srt]
port=0
[rtp_proxy]
port=0
[shell]
port=0
[hook]
enable=0
''')
            with (self.work/'child.log').open('ab') as log:
                self.child = subprocess.Popen([str(self.binary), '-c', str(cfg), '-t', '2', '--affinity=0'],
                    cwd=self.work, stdout=log, stderr=subprocess.STDOUT)
            try:
                self.pidfd = os.pidfd_open(self.child.pid)
                if not Path(f'/proc/{self.child.pid}/exe').samefile(self.binary):
                    raise OSError('Unexpected binary')
                self.generation = secrets.token_hex(32)
            except Exception:
                self.stop_unlocked()
                raise

    def stop_unlocked(self):
        if self.child is not None:
            if self.child.poll() is None:
                self.child.kill()
            self.child.wait(timeout=5)
            self.child = None
        if self.pidfd is not None:
            os.close(self.pidfd)
            self.pidfd = None
        self.generation = None

    def stop(self):
        with self.guard:
            self.stop_unlocked()

    def close(self):
        self.api.shutdown()
        self.api.server_close()
        self.thread.join(3)
        self.stop()

    def _alive(self):
        if self.child is None or self.pidfd is None or self.generation is None:
            return False
        check = select.poll()
        check.register(self.pidfd, select.POLLIN | select.POLLERR | select.POLLHUP)
        return not check.poll(0)

    def _owned(self, client_port):
        if not self._alive():
            return False
        child = Path(f'/proc/{self.child.pid}')
        if not (child/'exe').samefile(self.binary):
            return False
        local = f'{TCP4}:{self.port:04X}'
        remote = f'{TCP4}:{client_port:04X}'
        # Table may include other processes in this namespace: verify exact socket inode
        # in only the supervised child's own descriptor directory, not all process fds.
        inodes = set()
        for entry in (child/'fd').iterdir():
            try:
                name = os.readlink(entry)
            except FileNotFoundError:
                continue
            if name.startswith('socket:[') and name.endswith(']'):
                inodes.add(name[8:-1])
        with (child/'net/tcp').open() as table:
            next(table)
            for line in table:
                f = line.split()
                if len(f) > 9 and (f[1],f[2],f[3]) == (local,remote,'01') and f[9] in inodes:
                    return self._alive()
        return False

    def _verified_probe(self):
        if not self._alive():
            return False
        with socket.create_connection((LOOPBACK,self.port), timeout=.4) as conn:
            local_port = conn.getsockname()[1]
            for _ in range(12):
                if self._owned(local_port):
                    break
                time.sleep(.012)
            else:
                return False
            data = urllib.parse.urlencode({'secret':self.secret}).encode()
            conn.sendall((f'POST /index/api/getServerConfig HTTP/1.1\r\nHost: 127.0.0.1\r\n'
                         f'Connection: keep-alive\r\nContent-Type: application/x-www-form-urlencoded\r\n'
                         f'Content-Length: {len(data)}\r\n\r\n').encode()+data)
            reply = http.client.HTTPResponse(conn)
            reply.begin()
            if reply.status != 200 or reply.will_close or reply.length is None or not 0 < reply.length <= LIMIT:
                return False
            data = json.loads(reply.read(LIMIT+1))
            return bool(self._owned(local_port) and data.get('code') == 0
                and data['data'][0].get('general.mediaServerId') == self.node)

    def identity(self, nonce, issued_ms):
        # Reject before opening a connection and bound replay storage within the test prototype.
        with self.guard:
            # Requests age out before the replay set can be forgotten. Backwards
            # changes beyond allowed skew reject instead of refreshing credentials.
            if not 0 <= (time.time_ns() // 1_000_000) - issued_ms <= 10_000:
                return 409, {'result':'UNKNOWN'}
            deadline = time.monotonic()
            self.nonces = {n:t for n,t in self.nonces.items() if t > deadline}
            if nonce in self.nonces:
                return 409, {'result':'UNKNOWN'}
            if len(self.nonces) >= 256:
                return 429, {'result':'UNKNOWN'}
            self.nonces[nonce] = deadline + 30
            try:
                if self._verified_probe():
                    return 200, {'result':'IDENTITY','node':self.node,'client':self.client,
                                  'nonce':nonce,'issued_ms':issued_ms,'generation':self.generation}
            except (OSError, ValueError, IndexError, KeyError, TypeError, AttributeError, http.client.HTTPException):
                pass
            return 503, {'result':'UNKNOWN'}
