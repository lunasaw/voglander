"""Two actual GB28181 UDP UAs; only runs against an isolated loopback test deployment."""
from datetime import datetime
from hashlib import md5
import json
import os
import re
import socket
import sys
import time
from urllib.request import Request, build_opener, ProxyHandler
from uuid import uuid4

SERVER = ('127.0.0.1', 5060)
PLATFORM = '34020000002000000001'
PASSWD = os.environ['VOG_TEST_SIP_PASSWORD']
ROOT = 'http://127.0.0.1:18181'
IDS = ['34020000001320000081','34020000001320000082']
NET = build_opener(ProxyHandler({}))


def h(value):
    return md5(value.encode(), usedforsecurity=False).hexdigest()


class UA:
    def __init__(self, identifier):
        self.id = identifier
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(('127.0.0.1', 0))
        self.sock.settimeout(4)
        self.port = self.sock.getsockname()[1]
        self.sequence = 0

    def request(self, method, body='', authorization='', expires=300):
        self.sequence += 1
        cseq = self.sequence
        call = uuid4().hex
        uri = f'sip:{PLATFORM}@127.0.0.1:5060'
        local = f'sip:{self.id}@127.0.0.1:{self.port}'
        headers = [
            f'{method} {uri} SIP/2.0', f'Via: SIP/2.0/UDP 127.0.0.1:{self.port};branch=z9hG4bK{uuid4().hex};rport',
            f'From: <{local}>;tag={uuid4().hex[:10]}', f'To: <{uri}>', f'Call-ID: {call}',
            f'CSeq: {cseq} {method}', f'Contact: <{local}>', 'Max-Forwards: 70',
        ]
        if method == 'REGISTER':
            headers.append(f'Expires: {expires}')
        if authorization:
            headers.append('Authorization: Digest '+authorization)
        payload = body.encode('utf-8')
        if body:
            headers.append('Content-Type: Application/MANSCDP+xml')
        headers.append(f'Content-Length: {len(payload)}')
        wire = ('\r\n'.join(headers)+'\r\n\r\n').encode()+payload
        for _ in range(3):
            self.sock.sendto(wire, SERVER)
            try:
                while True:
                    response = self.sock.recv(65535).decode(errors='replace')
                    if f'Call-ID: {call}'.lower() in response.lower() and response.startswith('SIP/2.0 '):
                        status = int(response.split()[1])
                        if status >= 200:
                            return status, response, uri
            except TimeoutError:
                continue
        raise RuntimeError('No SIP response in isolated acceptance')

    def register(self, expires=300):
        code, response, uri = self.request('REGISTER', expires=expires)
        if code == 401:
            line = next(line for line in response.splitlines() if line.lower().startswith('www-authenticate:'))
            attrs = {m[0].lower():m[1] for m in re.findall(r'(\w+)="([^"]*)"',line)}
            realm,nonce = attrs['realm'],attrs['nonce']
            prefix = f'username="{self.id}",realm="{realm}",nonce="{nonce}",uri="{uri}"'
            first = h(f'{self.id}:{realm}:{PASSWD}')
            second = h(f'REGISTER:{uri}')
            if 'auth' in attrs.get('qop','').split(','):
                cnonce = uuid4().hex[:14]
                result = h(f'{first}:{nonce}:00000001:{cnonce}:auth:{second}')
                prefix += f',qop=auth,nc=00000001,cnonce="{cnonce}"'
            else:
                result = h(f'{first}:{nonce}:{second}')
            code, _, _ = self.request('REGISTER', authorization=f'{prefix},response="{result}",algorithm=MD5', expires=expires)
        assert code == 200, f'{self.id} registration returned {code}'

    def location(self, lon, lat):
        timestamp = datetime.now().astimezone().strftime('%Y-%m-%dT%H:%M:%S')
        body = f'''<?xml version="1.0" encoding="UTF-8"?>
<Notify><CmdType>MobilePosition</CmdType><SN>{self.sequence+1}</SN><DeviceID>{self.id}</DeviceID>
<Time>{timestamp}</Time><Longitude>{lon}</Longitude><Latitude>{lat}</Latitude>
<Speed>0.0</Speed><Direction>0.0</Direction><Altitude>50.0</Altitude></Notify>'''
        code, _, _ = self.request('MESSAGE',body)
        assert code == 200, f'{self.id} position returned {code}'


def http(path, token=None, body=None):
    headers = {'Content-Type':'application/json'}
    if token:
        headers['Authorization'] = 'Bearer '+token
    with NET.open(Request(ROOT+path, headers=headers, data=json.dumps(body).encode() if body else None),timeout=10) as f:
        result = json.load(f)
        assert result['code'] == 0, result
        return result['data']


if __name__ == '__main__':
    token = http('/auth/login', body={'username':'admin','password':os.environ['VOG_ADMIN_PASSWORD']})['accessToken']
    assert '/device-map' in [row['path'] for row in http('/system/menu/permissions',token)]
    points = [(116.3971283,39.9165274),(116.3968011,39.9169062)]
    identifiers = IDS[:]
    if '--five' in sys.argv:
        identifiers.extend(f'340200000013200000{idx}' for idx in (83,84,85))
        points.extend(((116.3945,39.9181),(116.3928,39.9174),(116.3906,39.9156)))
    units = [UA(identifier) for identifier in identifiers]
    def pins():
        v = http('/api/v1/device-map',token)
        return v, {row['deviceId']:row for row in v['devices']}

    for unit in units:
        unit.register()
        for _ in range(30):
            _, before = pins()
            if unit.id in before and before[unit.id]['status'] == 1:
                break
            time.sleep(.25)
        assert unit.id in before and before[unit.id]['status'] == 1, before

    for step in range(2):
        requested = [(p[0]+step*.000018,p[1]) for p in points]
        for unit, expected in zip(units,requested):
            unit.location(*expected)
            for _ in range(35):
                view, seen = pins()
                if seen[unit.id].get('raw') == list(expected):
                    break
                time.sleep(.20)
            assert seen[unit.id].get('raw') == list(expected), seen
        if step == 0:
            first_at = int(time.time()*1000)
            time.sleep(5)
    assert view['coordinateSystem'] == 'WGS84'
    previous = http(f'/api/v1/device-map/position-at?source=north&millis={first_at}',token)
    assert previous['raw'] == list(points[0]), previous
    for source, point in zip(('north','studio','west','plaza','east'), points, strict=False):
        coord = http(f'/api/v1/device-map/position-at?source={source}&millis={int(time.time()*1000)}',token)
        assert coord and coord['raw'] == [point[0]+.000018,point[1]], (source,coord)
    for unit in units: unit.sock.close()
    print(f'PASS: {len(units)} isolated UAs registered and reported repeated raw positions; historical bindings matched')
