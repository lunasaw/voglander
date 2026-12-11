"""Drive the isolated prototype against a real local MediaServer binary."""
import argparse
import hashlib
import http.client
import http.server
import json
from pathlib import Path
import secrets
import ssl
import subprocess
import tempfile
import threading
import time
from unittest.mock import patch
from supervisor import Supervisor, LOOPBACK

def run(binary):
    with tempfile.TemporaryDirectory(prefix='zlm-supervisor-test.') as d:
        dir = Path(d)
        for name in ('server','peer','wrong'):
            subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes','-sha256','-days','1',
                '-keyout',str(dir/f'{name}.key'),'-out',str(dir/f'{name}.crt'),'-subj',f'/CN={name}',
                '-addext','subjectAltName=IP:127.0.0.1'],check=True, stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        peer_pin = hashlib.sha256(ssl.PEM_cert_to_DER_cert((dir/'peer.crt').read_text())).hexdigest()
        trust = dir/'trust.pem'
        trust.write_bytes((dir/'peer.crt').read_bytes() + (dir/'wrong.crt').read_bytes())
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.minimum_version = ssl.TLSVersion.TLSv1_2
        tls.load_cert_chain(dir/'server.crt',dir/'server.key')
        tls.load_verify_locations(cafile=trust)
        tls.verify_mode = ssl.CERT_REQUIRED
        service = Supervisor(binary,dir,'zlm-generation-fixture','fixture-lunasaw',peer_pin,tls)

        def request(nonce, identity='fixture-lunasaw', who='peer', issued_ms=None):
            ctx = ssl.create_default_context(cafile=dir/'server.crt')
            if who:
                ctx.load_cert_chain(dir/f'{who}.crt',dir/f'{who}.key')
            conn = http.client.HTTPSConnection(LOOPBACK,service.api.server_port,timeout=3,context=ctx)
            try:
                conn.request('POST','/internal/node-generation/v1/identity',
                    json.dumps({'node':'zlm-generation-fixture','client':identity,'nonce':nonce,
                        'issued_ms':time.time_ns() // 1_000_000 if issued_ms is None else issued_ms}),
                    {'Content-Type':'application/json'})
                reply = conn.getresponse()
                assert reply.getheader('Cache-Control') == 'no-store'
                return reply.status,json.loads(reply.read())
            finally:
                conn.close()

        def good():
            for _ in range(20):
                nonce = secrets.token_hex(32)
                status,result = request(nonce)
                if status == 200:
                    assert result['nonce'] == nonce and result['result']=='IDENTITY'
                    return nonce,result['generation']
                time.sleep(.1)
            raise RuntimeError('No process-owned connection was verified')

        fail = {'result':'UNKNOWN'}
        try:
            assert request(secrets.token_hex(32)) == (503,fail)
            service.start()
            nonce, a = good()
            assert good()[1] == a
            assert request(nonce) == (409,fail)
            assert request(secrets.token_hex(32),issued_ms=time.time_ns() // 1_000_000 - 11_000) == (409,fail)
            assert request(secrets.token_hex(32),issued_ms=time.time_ns() // 1_000_000 + 4_000) == (409,fail)
            assert request(secrets.token_hex(32),identity='site-intruder') == (403,fail)
            assert request(secrets.token_hex(32),who='wrong') == (403,fail)
            try:
                request(secrets.token_hex(32),who=None)
                raise AssertionError('An absent TLS client cert was accepted')
            except (ssl.SSLError, ConnectionError):
                pass
            with patch.object(service,'_owned',side_effect=PermissionError):
                assert request(secrets.token_hex(32)) == (503,fail)
            assert good()[1] == a
            child = service.child
            child.kill()
            child.wait(timeout=4)
            assert request(secrets.token_hex(32)) == (503,fail)
            service.stop()
            service.start()
            assert good()[1] != a
            assert request(nonce) == (409,fail)

            # Point the prototype at a same-namespace impostor while its own pidfd
            # is still alive. No bytes containing the fixture secret may reach it.
            seen = []
            class Impostor(http.server.BaseHTTPRequestHandler):
                def do_POST(self):
                    seen.append(self.path)
                    self.send_response(200)
                    self.end_headers()
                def log_message(self,*_):
                    pass
            dummy = http.server.ThreadingHTTPServer((LOOPBACK,0),Impostor)
            background = threading.Thread(target=dummy.serve_forever,daemon=True)
            background.start()
            original = service.port
            try:
                service.port = dummy.server_port
                assert request(secrets.token_hex(32)) == (503,fail)
                assert not seen
            finally:
                service.port = original
                dummy.shutdown()
                dummy.server_close()
                background.join(3)
            assert good()[1] != a
            print(json.dumps({'result':'PASS','real_zlm':True,'stable_within_generation':True,
                'distinct_after_restart':True,'peer_cert_wrong_denied':True,'peer_cert_missing_denied':True,
                'identity_mismatch_denied':True,'replay_across_restart_denied':True,
                'process_dead_denied':True,'process_probe_denied':True,'foreign_listener_denied_before_http':True,
                'expired_future_challenge_denied':True,'listeners_loopback_only':True,'media_terminal_or_release':False},sort_keys=True))
        finally:
            service.close()

if __name__ == '__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--zlm-bin',required=True,type=Path)
    run(parser.parse_args().zlm_bin)
