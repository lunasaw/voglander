"""Disposable two-site Linux lab. All hosts are local to an offline container."""
import hashlib
import importlib
import json
import os
import secrets
import socket
import ssl
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

BASE = Path(__file__).resolve().parents[1]
ROOT = BASE.parents[1]
RUN = Path('/tmp/sites')
JAR = Path('/candidate.jar')
ZLM = '/opt/media/bin/MediaServer'
WORKER = BASE / 'profile-g/archive-worker.py'
os.environ.update(CASCADE_RUN=str(RUN), NO_PROXY='*')
sys.path.insert(0, str(BASE))
wire = importlib.import_module('two_voglander')

PARENT, CHILD = wire.PARENT, wire.CHILD
MANAGED, ORDINARY, UNPREPARED = wire.ALIAS, '34020000001320000095', '34020000001320000096'
NODES = {'lower': 'zlm-lab', 'upper': 'zlm-upper'}
PASSWORD = secrets.token_hex(24)
wire.SECRET = secrets.token_hex(20)


def spawn(folder, label, args, **env):
    with (folder / (label + '.log')).open('ab') as output:
        return subprocess.Popen(args, cwd=folder, stdin=subprocess.DEVNULL, stdout=output,
                                stderr=subprocess.STDOUT, env=dict(os.environ, **env))


def execute(*args):
    try:
        result = subprocess.run(args, cwd=RUN, stdin=subprocess.DEVNULL, capture_output=True,
                                timeout=25, check=True)
    except subprocess.SubprocessError:
        raise RuntimeError(f'{args[0]} failed') from None
    if args[0] == 'ffmpeg' and result.stderr:
        raise RuntimeError('FFmpeg reported decode errors')
    return result.stdout


def certificates():
    RUN.mkdir(mode=0o700)
    execute('openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-subj', '/CN=Lab only',
            '-out', 'ca.pem', '-keyout', 'ca.key', '-days', '1')
    execute('keytool', '-importcert', '-noprompt', '-storetype', 'PKCS12', '-keystore',
            'trust.p12', '-storepass', PASSWORD, '-alias', 'lab', '-file', 'ca.pem')
    (RUN / 'ext').write_text('subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth,clientAuth\n')
    pins = {}
    for name in ('upper', 'lower', 'upper-node', 'lower-node'):
        execute('openssl', 'req', '-newkey', 'rsa:2048', '-nodes', '-subj', f'/CN={name}',
                '-out', 'request', '-keyout', name + '.key')
        execute('openssl', 'x509', '-req', '-in', 'request', '-CA', 'ca.pem', '-CAkey', 'ca.key',
                '-CAcreateserial', '-days', '1', '-extfile', 'ext', '-out', name + '.pem')
        execute('openssl', 'pkcs12', '-export', '-in', name + '.pem', '-inkey', name + '.key',
                '-certfile', 'ca.pem', '-passout', 'pass:' + PASSWORD, '-out', name + '.p12')
        pins[name] = hashlib.sha256(execute('openssl', 'x509', '-in', name + '.pem', '-outform', 'der')).hexdigest()
    return pins


def context(name=None):
    tls = ssl.create_default_context(cafile=RUN / 'ca.pem')
    if name:
        tls.load_cert_chain(RUN / (name + '.pem'), RUN / (name + '.key'))
    return tls


def ready(process, port, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f'fixture for port {port} exited with code {process.returncode}')
        try:
            with socket.create_connection(('127.0.0.1', port), timeout=1):
                return
        except OSError:
            time.sleep(.2)
    raise AssertionError(f'port {port} not ready')


def bridge(port, root):
    """ZLM HTTP hook only. Never forward peer calls, credentials or certificate attributes."""
    tls = context()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            if self.path != '/index/hook/on_stream_changed':
                return self.send_error(404)
            body = self.rfile.read(int(self.headers['Content-Length']))
            req = Request(root + self.path, data=body, headers={'Content-Type': 'application/json'})
            try:
                with urlopen(req, timeout=6, context=tls) as res:
                    data = res.read()
                    self.send_response(res.status)
                    self.send_header('Content-Type', 'application/json')
                    self.send_header('Content-Length', str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
            except OSError:
                self.send_error(502)

    server = ThreadingHTTPServer(('127.0.0.1', port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()


class Site(wire.Http):
    def __init__(self, lane, pins):
        upper = lane == 'upper'
        self.lane = lane
        self.node = NODES[lane]
        self.peer = 'lower' if upper else 'upper'
        self.path = RUN / lane
        (self.path / 'home').mkdir(parents=True)
        self.pins = pins
        self.redis = 17379 if upper else 16379
        self.web = 19181 if upper else 18181
        self.media = 19082 if upper else 18082
        self.port = 19444 if upper else 18444
        self.tls = context()
        self.root = f'https://127.0.0.1:{self.web}'
        self.token = None
        ini = (ROOT / 'scripts/lab-e2e/zlm.ini').read_text()
        config = {'18181/index': f'{self.web + 1}/index'}
        if upper:
            config.update({'18082': '19082', '11935': '12935', '18000': '19000',
                           '18554': '19554', '11000': '12000', '31000-31063': '32000-32063',
                           'zlm-lab': self.node})
        config['voglander-local-lab'] = wire.SECRET
        for key, value in config.items():
            ini = ini.replace(key, value)
        (self.path / 'zlm.ini').write_text(ini + '\n[srt]\nport=' + ('19010' if upper else '18010') + '\n')
        bridge(self.web + 1, self.root)
        redis = spawn(self.path, 'redis', ['redis-server', '--bind', '127.0.0.1', '--port',
                                          str(self.redis), '--save', '', '--appendonly', 'no'])
        ready(redis, self.redis)
        self.launch_node()
        self.launch_web()

    def launch_node(self):
        name = self.lane + '-node'
        self.supervisor = spawn(self.path, 'supervisor', [
            'python3', ROOT / 'deploy/managed-media/supervisor.py', '--zlm-bin', ZLM, '--config',
            self.path / 'zlm.ini', '--site', self.lane, '--node', self.node, '--role', self.lane.upper(),
            '--bind', '127.0.0.1', '--port', str(self.port), '--cert', RUN / (name + '.pem'),
            '--key', RUN / (name + '.key'), '--ca', RUN / 'ca.pem', '--client-pin', self.pins[self.lane],
            '--archive-worker', WORKER])
        ready(self.supervisor, self.media)

    def launch_web(self):
        upper = self.lane == 'upper'
        ssl_settings = {'key-store': str(RUN / (self.lane + '.p12')), 'key-store-password': PASSWORD,
                        'key-store-type': 'PKCS12', 'trust-store': str(RUN / 'trust.p12'),
                        'trust-store-password': PASSWORD, 'trust-store-type': 'PKCS12',
                        'enabled': 'true', 'client-auth': 'want'}
        peer = {'enabled': 'true', 'local-site': self.lane, 'peer-site': self.peer,
                'local-role': self.lane.upper(), 'peer-cert-sha256': self.pins[self.peer]}
        mode = {'enabled': 'true', 'node-id': self.node, 'platform-id': PARENT, 'device-id': CHILD,
                'channels': MANAGED if upper else MANAGED + ',' + UNPREPARED,
                'node-url': f'https://127.0.0.1:{self.port}', 'node-cert-sha256': self.pins[self.lane + '-node'],
                'peer-url': 'https://127.0.0.1:' + ('18181' if upper else '19181'),
                'key-store': ssl_settings['key-store'], 'key-password': PASSWORD,
                'trust-store': ssl_settings['trust-store'], 'trust-password': PASSWORD}
        settings = {
            'spring.profiles.active': 'dev,repo,inte,lab', 'server.address': '127.0.0.1', 'server.port': self.web,
            'spring.data.redis.host': '127.0.0.1', 'spring.data.redis.port': self.redis,
            'spring.datasource.dynamic.datasource.master.url': f'jdbc:sqlite:{self.path}/vog.db?journal_mode=WAL&busy_timeout=5000',
            'local.sip.server.ip': '127.0.0.1', 'local.sip.server.listen-ip': '127.0.0.1',
            'local.sip.server.port': 25060 if upper else 5060, 'local.sip.server.password': PASSWORD,
            'local.sip.client.ip': '127.0.0.1', 'local.sip.client.domain': '127.0.0.1',
            'local.sip.client.listen-ip': '127.0.0.1', 'local.sip.client.port': 26061 if upper else 5061,
            'local.sip.client.enabled': 'false' if upper else 'true',
            'local.sip.client.clientId': '34020000002000000199' if upper else CHILD,
            'local.gateway.node-id': 'cascade-' + self.lane, 'local.zlm.host': '127.0.0.1',
            'local.zlm.port': self.media, 'local.zlm.server-id': self.node, 'local.zlm.secret': wire.SECRET,
            'voglander.protocol-lab.enabled': 'false', 'voglander.media.sdp-ip': '127.0.0.1',
            'voglander.onvif.allowed-subnets': '127.0.0.1/32',
        }
        if upper:
            settings.update({'local.sip.server.serverId': PARENT, 'local.sip.server.domain': PARENT})
        else:
            settings.update({'voglander.onvif.cascade-archive.enabled': 'true',
                             'voglander.onvif.cascade-archive.worker': str(WORKER),
                             'voglander.onvif.cascade-archive.local-rtmp-port': '11935'})
        for prefix, group in [('server.ssl', ssl_settings), ('voglander.cascade.managed-peer', peer),
                              ('voglander.cascade.managed-media', mode)]:
            settings.update({f'{prefix}.{k}': v for k, v in group.items()})
        config = self.path / 'lab.properties'
        config.write_text(''.join(f'{k}={v}\n' for k, v in settings.items()))
        self.app = spawn(self.path, 'application', [
            'java', '-XX:ActiveProcessorCount=2', '-Xmx512m', f'-Duser.home={self.path}/home', '-jar', JAR,
            f'--spring.config.additional-location=file:{config}'], VOG_JWT_SECRET=secrets.token_hex(32))

    def messages(self):
        return (self.path / 'home/logs/voglander/voglander-info.log').read_text()

    def connect(self):
        self.token = None
        ready(self.app, self.web, 75)
        self.login()

    def api(self, path, method='GET', data=None):
        headers = {'Content-Type': 'application/json'}
        if self.token:
            headers['Authorization'] = 'Bearer ' + self.token
        body = json.dumps(data).encode() if data is not None else b'' if method == 'POST' else None
        req = Request(self.root + path, data=body, headers=headers, method=method)
        try:
            with urlopen(req, context=self.tls, timeout=45) as response:
                result = json.load(response)
        except HTTPError as error:
            raise RuntimeError(f'{path}: HTTP {error.code}') from error
        if result.get('code') != 0:
            raise RuntimeError(f'{path}: code {result.get("code")}')
        return result.get('data')
