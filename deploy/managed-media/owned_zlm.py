"""Private local transport for one process generation of ZLMediaKit."""
import configparser
import ctypes
from dataclasses import dataclass, field
import http.client
import json
import os
from pathlib import Path
import secrets
import select
import signal
import socket
import subprocess
import sys
import time
import urllib.parse

HOST = '127.0.0.1'
VHOST = '__defaultVhost__'
REPLY_LIMIT = 2 * 1024 * 1024


class Unknown(Exception):
    """An operation or observation could not be verified."""


def confirm(ok):
    if not ok:
        raise Unknown()


def rows(reply):
    confirm(type(reply) is dict and not (reply.keys() - {'code', 'data'}))
    confirm(type(reply.get('code')) is int and reply['code'] == 0)
    data = reply.get('data', [])
    confirm(type(data) is list)
    return data


@dataclass
class Media:
    binding: dict
    started: bool = False
    closing: bool = False
    stopped: bool = False
    proxy: bool = False
    ssrc: str = ''
    port: int = 0
    children: list = field(default_factory=list)

    @property
    def source(self):
        return dict(vhost=VHOST, app=self.binding['app'], stream=self.binding['stream'])

    @property
    def key(self):
        return '/'.join(self.source.values())


class OwnedZlm:
    """No reattachment or generation reuse. All operations target the same direct child."""

    def __init__(self, binary, config, node, worker):
        self.binary = binary.resolve(strict=True)
        self.config = config.resolve(strict=True)
        self.worker = worker.resolve(strict=True) if worker else None
        ini = configparser.ConfigParser(interpolation=None, strict=False, delimiters=('=',))
        ini.read(self.config)
        self.secret = ini['api']['secret']
        self.name = node
        self.port = ini.getint('http', 'port')
        self.rtmp = ini.getint('rtmp', 'port', fallback=0)
        confirm(self.secret and ini['general']['mediaServerId'] == node)
        self.workers = set()

    @staticmethod
    def _spawn(args, **kwargs):
        # Single-threaded server. Kill the owned process if the supervisor itself
        # is terminated, including between fork and installing the death signal.
        supervisor_pid = os.getpid()
        prctl = ctypes.CDLL(None).prctl

        def parent_death():
            if prctl(1, signal.SIGKILL, 0, 0, 0) != 0 or os.getppid() != supervisor_pid:
                os._exit(1)

        return subprocess.Popen(args, stderr=subprocess.DEVNULL, preexec_fn=parent_death, **kwargs)

    def __enter__(self):
        self.child = self._spawn([str(self.binary), '-c', str(self.config), '-t', '2', '--affinity=0', '-l', '4'],
                                 stdout=subprocess.DEVNULL, stdin=subprocess.DEVNULL)
        self.pidfd = None
        try:
            self.pidfd = os.pidfd_open(self.child.pid)
            self.proc = Path(f'/proc/{self.child.pid}')
            confirm(self.alive())
            self.generation = secrets.token_hex(32)
            return self
        except BaseException:
            self.__exit__()
            raise

    def __exit__(self, *_):
        self._reap([*self.workers, self.child])
        if self.pidfd is not None:
            os.close(self.pidfd)

    def _reap(self, processes):
        for process in processes:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=2)
            self.workers.discard(process)

    def alive(self):
        poller = select.poll()
        poller.register(self.pidfd, select.POLLIN | select.POLLHUP | select.POLLERR)
        return not poller.poll(0) and (self.proc / 'exe').samefile(self.binary)

    def _owned(self, client_port):
        """Prove the inverse TCP tuple is accepted by this child, not only its namespace."""
        confirm(self.alive())
        sockets = set()
        for entry in (self.proc / 'fd').iterdir():
            try:
                sockets.add(os.readlink(entry))
            except FileNotFoundError:
                continue
        # Stock Linux builds often listen on :: via dual-stack sockets.
        # Both tuples below name the IPv4 loopback accepted from this client.
        for family, address in [('tcp', '0100007F'), ('tcp6', '0000000000000000FFFF00000100007F')]:
            local = f'{address}:{self.port:04X}'
            remote = f'{address}:{client_port:04X}'
            with (self.proc / 'net' / family).open() as table:
                next(table)
                for line in table:
                    fields = line.split()
                    if fields[1:4] == [local, remote, '01'] and f'socket:[{fields[9]}]' in sockets:
                        return self.alive()
        return False

    def _api(self, method, **params):
        confirm(self.alive())
        with socket.create_connection((HOST, self.port), timeout=7) as conn:
            client_port = conn.getsockname()[1]
            for _ in range(12):
                if self._owned(client_port):
                    break
                time.sleep(.012)
            else:
                raise Unknown()
            data = json.dumps(dict(secret=self.secret, **params), separators=(',', ':')).encode()
            conn.sendall((f'POST /index/api/{method} HTTP/1.1\r\nHost: {HOST}:{self.port}\r\n'
                          'Connection: keep-alive\r\nContent-Type: application/json\r\n'
                          f'Content-Length: {len(data)}\r\n\r\n').encode() + data)
            with http.client.HTTPResponse(conn) as reply:
                reply.begin()
                confirm(reply.status == 200 and not reply.will_close and reply.length is not None
                        and 0 < reply.length <= REPLY_LIMIT)
                result = json.loads(reply.read())
            confirm(self._owned(client_port))
            confirm(type(result) is dict and type(result.get('code')) is int and result['code'] == 0)
            return result

    def verify(self):
        config = rows(self._api('getServerConfig'))
        confirm(len(config) == 1 and config[0].get('general.mediaServerId') == self.name)

    def _receiver(self, media):
        found = False
        for row in rows(self._api('listRtpServer')):
            stream_id = row.get('stream_id', row.get('streamId'))
            confirm(isinstance(stream_id, str) and stream_id and row.get('streamId', stream_id) == stream_id)
            if stream_id == media.binding['stream']:
                confirm(not found and row.get('port') == media.port
                        and row.get('app') == 'rtp' and row.get('vhost') == VHOST)
                found = True
        return found

    def _proxy(self, media):
        present = False
        for row in rows(self._api('listStreamProxy')):
            key = row.get('key')
            confirm(isinstance(key, str) and key)
            if key == media.key:
                present = True
        return present

    def _published(self, media):
        listing = rows(self._api('getMediaList', **media.source))
        for row in listing:
            confirm(all(row.get(k) == v for k, v in media.source.items()))
        return bool(listing)

    def _senders(self, media):
        reply = self._api('listRtpSender', **media.source)
        # ZLM returns a list of SSRC strings only while the source still exists.
        confirm(not (reply.keys() - {'code', 'data', 'bytesSpeed', 'totalBytes'}))
        values = reply.get('data', [])
        confirm(isinstance(values, list) and all(isinstance(v, str) and v.isdigit() for v in values))
        return values

    def _udp_free(self, port):
        # An egress may be invisible to listRtpSender after its source disappears.
        # A bound port, including one reused by another stream, is not absence.
        for family in ('udp', 'udp6'):
            with (self.proc / 'net' / family).open() as table:
                next(table)
                for line in table:
                    if int(line.split()[1].rsplit(':', 1)[1], 16) == port:
                        return False
        confirm(self.alive())
        return True

    def open(self, media):
        confirm(not self._receiver(media) and not self._published(media))
        result = self._api('openRtpServer', port=0, tcp_mode=0, stream_id=media.binding['stream'])
        port = result.get('port')
        confirm(type(port) is int and 1024 <= port <= 65535)
        media.port = port
        confirm(self._receiver(media))
        return port

    def _archive(self, media, req):
        confirm(self.worker and 1 <= self.rtmp <= 65535)
        config = {k: req[k] for k in ('uri', 'username', 'password', 'from', 'to')}
        raw = json.dumps(config).encode()
        confirm(len(raw) <= 8192)
        producer = self._spawn([sys.executable, str(self.worker)], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        self.workers.add(producer)
        media.children.append(producer)
        try:
            publish = f'rtmp://{HOST}:{self.rtmp}/managed/{media.binding["stream"]}'
            relay = self._spawn(['ffmpeg', '-nostdin', '-v', 'error', '-f', 'flv', '-probesize', '2048',
                                 '-analyzeduration', '300000', '-i', 'pipe:0', '-c', 'copy', '-f', 'flv', publish],
                                stdin=producer.stdout, stdout=subprocess.DEVNULL)
            self.workers.add(relay)
            media.children.append(relay)
        finally:
            producer.stdout.close()
        with producer.stdin:
            producer.stdin.write(raw)

    def start(self, media, req):
        confirm(not self._proxy(media) and not self._published(media))
        media.ssrc = req['ssrc']
        if req['from']:
            self._archive(media, req)
        else:
            uri = urllib.parse.urlsplit(req['uri'])
            if req['username'] or req['password']:
                login = ':'.join(urllib.parse.quote(req[k], safe='') for k in ('username', 'password'))
                uri = uri._replace(netloc=login + '@' + uri.netloc)
            media.proxy = True
            result = self._api('addStreamProxy', **media.source, url=uri.geturl(), timeout_sec=5,
                               retry_count=1, auto_close=0, enable_mp4=0, enable_hls=0)
            confirm(result['data']['key'] == media.key and self._proxy(media))
        deadline = time.monotonic() + 7
        while not self._published(media):
            confirm(time.monotonic() <= deadline and all(p.poll() is None for p in media.children))
            time.sleep(.08)
        result = self._api('startSendRtp', **media.source, ssrc=media.ssrc, dst_url=req['address'],
                           dst_port=req['port'], is_udp=1, use_ps=1, pt=96)
        port = result.get('local_port')
        confirm(type(port) is int and 1 <= port <= 65535)
        media.port = port
        confirm(self._senders(media) == [media.ssrc] and not self._udp_free(port))
        return port

    def present(self, media):
        if media.binding['role'] == 'UPPER':
            return self._receiver(media)
        return self._published(media) and media.ssrc in self._senders(media)

    def stop(self, media):
        if media.binding['role'] == 'UPPER':
            if self._receiver(media):
                confirm(self._api('closeRtpServer', stream_id=media.binding['stream']).get('hit') == 1)
            return
        if self._published(media):
            senders = self._senders(media)
            if media.ssrc in senders:
                self._api('stopSendRtp', **media.source, ssrc=media.ssrc)
                confirm(not self._senders(media))
            else:
                confirm(not senders)
        self._reap(media.children)
        if media.proxy and self._proxy(media):
            confirm(self._api('delStreamProxy', key=media.key)['data']['flag'] is True)

    def absent(self, media):
        confirm(media.stopped and media.started and media.port > 0)
        if media.binding['role'] == 'UPPER':
            if self._receiver(media):
                return False
        elif any(p.poll() is None for p in media.children) or self._proxy(media):
            return False
        return not self._published(media) and self._udp_free(media.port)
