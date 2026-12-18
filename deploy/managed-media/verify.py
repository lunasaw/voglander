"""Run only in an isolated Linux network namespace with synthetic media."""
import argparse
from contextlib import contextmanager
import hashlib
import http.client
import json
from pathlib import Path
import secrets
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
import uuid

HOST = '127.0.0.1'
HERE = Path(__file__).resolve().parent


def certificate(folder, name):
    key, cert = folder / f'{name}.key', folder / f'{name}.crt'
    subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
                    '-keyout', str(key), '-out', str(cert), '-subj', f'/CN={name}',
                    '-addext', f'subjectAltName=IP:{HOST}'],
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True, timeout=20)
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()


@contextmanager
def child(args):
    proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        yield proc
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=8)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=3)


class Site:
    def __init__(self, folder, role, offset, binary):
        self.role = role
        self.name = role.lower()
        self.port = 22000 + offset
        self.rtsp = self.port + 2
        self.rtmp = self.port + 3
        self.folder = folder
        self.node = self.name + '-media'
        self.pin = certificate(folder, self.name)
        self.backend = certificate(folder, self.name + '-backend')
        self.binary = binary
        config = f"""[api]
secret={secrets.token_hex(32)}
apiDebug=0
[general]
mediaServerId={self.node}
enableVhost=0
wait_add_track_ms=500
[http]
port={self.port + 1}
sslport=0
[rtmp]
port={self.rtmp}
sslport=0
[rtsp]
port={self.rtsp}
sslport=0
[rtp_proxy]
port=0
port_range={self.port + 10}-{self.port + 70}
[rtc]
port=0
tcpPort=0
[srt]
port=0
[shell]
port=0
[hook]
enable=0
"""
        self.ini = folder / (self.name + '.ini')
        self.ini.write_text(config)

    def run(self):
        return child([sys.executable, '-B', str(HERE / 'supervisor.py'), '--zlm-bin', str(self.binary),
                      '--config', str(self.ini), '--site', self.name, '--role', self.role,
                      '--node', self.node, '--port', str(self.port), '--client-pin', self.backend,
                      '--ca', str(self.folder / 'clients.pem'),
                      '--cert', str(self.folder / (self.name + '.crt')),
                      '--key', str(self.folder / (self.name + '.key'))])

    def call(self, op, leg=None, expected=200, nonce=None, client='self', **source):
        ctx = ssl.create_default_context(cafile=self.folder / (self.name + '.crt'))
        if client:
            client = self.name + '-backend' if client == 'self' else client
            ctx.load_cert_chain(self.folder / (client + '.crt'), self.folder / (client + '.key'))
        conn = http.client.HTTPSConnection(HOST, self.port, timeout=12, context=ctx)
        nonce = nonce or str(uuid.uuid4())
        body = dict(op=op, site=self.name, node=self.node, nonce=nonce,
                    issuedMs=time.time_ns() // 1_000_000, **(leg or {}), **source)
        try:
            conn.connect()
            leaf = hashlib.sha256(conn.sock.getpeercert(binary_form=True)).hexdigest()
            if leaf != self.pin:
                raise RuntimeError('unexpected server')
            conn.request('POST', '/v1/media', json.dumps(body), {'Content-Type': 'application/json'})
            reply = conn.getresponse()
            if reply.status != expected or reply.getheader('Cache-Control') != 'no-store':
                raise RuntimeError(f'{self.role} {op} received HTTP {reply.status}, expected {expected}')
            data = json.loads(reply.read())
            if expected == 200 and (data['nonce'], data['site'], data['node']) != (nonce, self.name, self.node):
                raise RuntimeError('wrong response binding')
            return data
        finally:
            conn.close()

    def identity(self):
        for _ in range(40):
            try:
                return self.call('identity')['generation']
            except (OSError, RuntimeError):
                time.sleep(.1)
        raise RuntimeError(f'{self.role} not ready')

    def bind(self, attempt):
        upper = self.role == 'UPPER'
        return dict(attempt=attempt, role=self.role, owner=str(uuid.uuid4()), generation=self.identity(),
                    app='rtp' if upper else 'managed', stream=('gb_managed_' if upper else '') + uuid.uuid4().hex)


class Integration(unittest.TestCase):
    def decode(self, url):
        out = subprocess.run(['ffmpeg', '-v', 'error', '-rtsp_transport', 'tcp', '-i', url,
                              '-map', '0:v:0', '-frames:v', '3', '-f', 'framemd5', '-'],
                             capture_output=True, check=True, timeout=14)
        self.assertFalse(out.stderr)
        self.assertIn(b'160x90', out.stdout)
        self.assertEqual(3, len({row.split(b',')[-1] for row in out.stdout.splitlines() if row.startswith(b'0,')}))

    def test_two_linux_children(self):
        with tempfile.TemporaryDirectory() as private:
            folder = Path(private)
            upper = Site(folder, 'UPPER', 0, self.binary)
            lower = Site(folder, 'LOWER', 100, self.binary)
            (folder / 'clients.pem').write_bytes(b''.join(f.read_bytes() for f in folder.glob('*-backend.crt')))
            with upper.run(), lower.run():
                attempt = str(uuid.uuid4())
                top, low = upper.bind(attempt), lower.bind(attempt)
                self.assertEqual(upper.identity(), top['generation'])
                upper.call('identity', expected=403, client='lower-backend')
                with self.assertRaises((ssl.SSLError, ConnectionError, http.client.RemoteDisconnected)):
                    upper.call('identity', client=None)
                opened = upper.call('open', top)
                self.assertEqual('PRESENT', opened['status'])
                self.assertEqual('PRESENT', upper.call('proof', top)['status'])
                upper.call('open', top, expected=409)
                upper.call('proof', top, nonce=opened['nonce'], expected=409)
                upper.call('stop', {**top, 'owner': str(uuid.uuid4())}, expected=409)
                feed = ['ffmpeg', '-re', '-f', 'lavfi', '-i', 'testsrc2=size=160x90:rate=10',
                        '-c:v', 'libx264', '-preset', 'ultrafast', '-g', '5', '-tune', 'zerolatency',
                        '-f', 'flv', f'rtmp://{HOST}:{lower.rtmp}/live/synthetic']
                with child(feed):
                    source = f'rtsp://{HOST}:{lower.rtsp}/live/synthetic'
                    time.sleep(1)
                    self.decode(source)
                    options = dict(uri=source, username='', password='', address=HOST, port=opened['port'],
                                   ssrc='0123456789', **{'from': '', 'to': ''})
                    self.assertEqual('PRESENT', lower.call('start', low, **options)['status'])
                    lower.call('start', low, expected=409, **options)
                    self.decode(f'rtsp://{HOST}:{upper.rtsp}/rtp/{top["stream"]}')
                    lower.call('stop', low)
                    self.assertEqual('PRESENT', upper.call('proof', top)['status'])
                    upper.call('stop', top)
                    for site, leg in ((upper, top), (lower, low)):
                        for _ in range(30):
                            if site.call('proof', leg)['status'] == 'TERMINAL_ABSENT':
                                break
                            time.sleep(.15)
                        else:
                            self.fail(f'{site.role} did not drain')
                        self.assertEqual('TERMINAL_ABSENT', site.call('proof', leg)['status'])
                    upper.call('open', top, expected=409)
                    lower.call('start', low, expected=409, **options)
            with upper.run():
                self.assertNotEqual(top['generation'], upper.identity())
                upper.call('proof', top, expected=409)
                upper.call('open', top, expected=409)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--zlm-bin', required=True, type=Path)
    Integration.binary = parser.parse_args().zlm_bin.resolve(strict=True)
    unittest.main(argv=[sys.argv[0]], verbosity=2)
