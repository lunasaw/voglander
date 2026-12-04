"""Soak the real scheduler, SQLite evidence ledger and five isolated FFmpeg fixtures.

Run only on a seeded single-site loopback lab. The optional control directory is
shared with the lab runner, which owns and restarts its child processes.
Provisioning the 93-second fixture repeatedly creates deliberate no-input gaps;
this is not a claim of 30 minutes of uninterrupted streams.
"""
import importlib.util
import json
import os
from datetime import datetime, timezone
from pathlib import Path
import time
from urllib.error import URLError
from urllib.request import Request
from uuid import uuid4

spec = importlib.util.spec_from_file_location('map_fixture', Path(__file__).with_name('map-position-e2e.py'))
gb = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gb)
API = '/api/v1/synthetic-vision/tasks'
SECONDS = int(os.getenv('VOG_SOAK_SECONDS', '1800'))
assert 180 <= SECONDS <= 7200
CONTROL = Path(os.environ['VOG_SOAK_CONTROL']) if os.getenv('VOG_SOAK_CONTROL') else None
terminal = {'COMPLETED', 'PARTIAL_COMPLETED', 'CANCELLED', 'FAILED'}
token = gb.http('/auth/login', body={'username': 'admin', 'password': os.environ['VOG_ADMIN_PASSWORD']})['accessToken']

def request(path, data=None, key=None):
    headers = {'Authorization': f'Bearer {token}', 'Content-Type': 'application/json'}
    if key:
        headers['Idempotency-Key'] = key
    return gb.NET.open(Request(gb.ROOT + path, headers=headers,
                               data=None if data is None else json.dumps(data).encode()), timeout=5)

def call(path, data=None, key=None):
    with request(path, data, key) as reply:
        envelope = json.load(reply)
    assert envelope['code'] == 0, envelope
    return envelope['data']

def emit(event, **evidence):
    print(json.dumps({'check': event, 'at': datetime.now(timezone.utc).isoformat(), **evidence}), flush=True)

def plan():
    headers = {'X-Vision-Token': os.environ['VOG_VISION_INTERNAL_TOKEN']}
    with gb.NET.open(Request('http://127.0.0.1:18889/task-fixture/plan', data=b'{}', headers=headers), timeout=5) as reply:
        return json.load(reply)['units']

def until(check, limit=80):
    deadline = time.monotonic() + limit
    last_error = None
    while time.monotonic() < deadline:
        try:
            found = check()
            if found:
                return found
        except (URLError, TimeoutError) as err:
            last_error = str(err)
        time.sleep(2)
    raise AssertionError(f'Acceptance condition timed out: {last_error}')

def events(task):
    evidence = []
    while True:
        page = call(f'{API}/{task}/events?offset={len(evidence)}&size=200')
        evidence.extend(page)
        if len(page) < 200:
            assert len({e['eventId'] for e in evidence}) == len(evidence), 'Duplicate durable event ID'
            return evidence

def read_clip(event):
    with request('/api/v1/synthetic-vision/evidence/' + event['clip']) as reply:
        assert reply.headers.get_content_type() == 'video/mp4'
        blob = reply.read()
        assert len(blob) > 1000 and b'ftyp' in blob[:32]
    import hashlib
    return hashlib.sha256(blob).hexdigest()

registered = call(API + '/channels')
assert len(registered) == 5
uas = [gb.UA(row['deviceId']) for row in registered]
for ua in uas:
    ua.register()
target = uas[0]
target_channel = registered[0]['channelId']
def report_catalog(ua, channel):
    code, _, _ = ua.request('MESSAGE', f'''<?xml version="1.0" encoding="UTF-8"?>
<Response><CmdType>Catalog</CmdType><SN>{ua.sequence + 1}</SN><DeviceID>{ua.id}</DeviceID><SumNum>1</SumNum>
<DeviceList Num="1"><Item><DeviceID>{channel}</DeviceID><Name>Fictional camera</Name><CivilCode>340200</CivilCode>
<ParentID>{ua.id}</ParentID><Parental>0</Parental><SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay>
<Secrecy>0</Secrecy><Status>ON</Status></Item></DeviceList></Response>''')
    assert code == 200, code
def device_status(device):
    return next(row['status'] for row in call('/api/v1/device-map')['devices'] if row['deviceId'] == device)
def recent_rounds(task):
    return call(f'{API}/{task}/rounds?size=10')
call(API + '/fixture', {})
until(lambda: len(plan()) == 5, 90)
started = time.monotonic()
command = {'template': 'CONTINUOUS_LIVE', 'detector': 'SYNTHETIC_FACE', 'subject': 'amber',
           'scheduledStart': datetime.fromtimestamp(time.time() + 3, timezone.utc).isoformat(),
           'durationSeconds': SECONDS, 'periodSeconds': 5}
key = uuid4().hex
job = call(API, command, key)['id']
assert call(API, command, key)['id'] == job
detail = lambda: call(API + '/' + job)
emit('start', seconds=SECONDS, cameras=5)
original = until(lambda: next((e for e in events(job) if e.get('clip')), None), 60)
original_digest = read_clip(original)
emit('initial-evidence', id=original['eventId'])
last_rounds = 0
last_report = 0
restarted = False
disconnect_checked = False
next_register = 60
provisions = 1
previous_full = True
gaps = 0
while True:
    status = detail()
    elapsed = int(time.monotonic() - started)
    rounds = sum(status.get(k) or 0 for k in ('successful', 'failed', 'missed', 'cancelled'))
    assert rounds >= last_rounds, 'Persisted progress regressed'
    last_rounds = rounds
    if elapsed - last_report >= 60 or status['state'] in terminal:
        emit('progress', seconds=elapsed, state=status['state'], counters={k:status.get(k) for k in
             ('successful', 'failed', 'missed', 'cancelled', 'plannedCount')}, media_cycles=provisions, gaps=gaps)
        last_report = elapsed
    if status['state'] in terminal:
        assert elapsed >= SECONDS - 15, 'Task terminated early'
        assert status['state'] in {'COMPLETED', 'PARTIAL_COMPLETED'}, status
        assert (status.get('successful') or 0) > 0
        break
    assert elapsed < SECONDS + 90, 'Task never reached a terminal state'
    if not disconnect_checked and elapsed >= 23:
        # Explicit GB28181 unregister; the FFmpeg publisher is deliberately
        # left running to prove the platform honors the device's actual state.
        target.register(expires=0)
        until(lambda: device_status(target.id) == 0, 15)
        old_ids = {row['id'] for row in recent_rounds(job)}
        def without_target():
            return next((r for r in recent_rounds(job) if r['id'] not in old_ids
                         and len(r.get('tested', [])) == 4
                         and target.id + ':' + target_channel not in r['tested']), None)
        missing = until(without_target, 25)
        before_register = {row['id'] for row in recent_rounds(job)}
        target.register()
        until(lambda: device_status(target.id) == 1, 15)
        report_catalog(target, target_channel)
        def with_target():
            return next((r for r in recent_rounds(job) if r['id'] not in before_register
                         and len(r.get('tested', [])) == 5
                         and target.id + ':' + target_channel in r['tested']), None)
        until(with_target, 75)
        emit('gb-offline-reconnect', unregister_status=200, offline_round=missing['id'], independently_tested_during_offline=4, tested_after_register=5)
        disconnect_checked = True
    if CONTROL and disconnect_checked and not restarted and elapsed >= 65:
        before = {e['eventId'] for e in events(job)}
        assert before
        (CONTROL / 'restart-backend.request').touch()
        until(lambda: (CONTROL / 'restart-backend.ready').exists(), 90)
        fresh = until(lambda: detail(), 60)
        assert fresh['state'] not in terminal, fresh
        assert before <= {e['eventId'] for e in events(job)}
        assert read_clip(original) == original_digest
        def resumed():
            fresh_status = detail()
            return fresh_status if (fresh_status.get('successful') or 0) > (status.get('successful') or 0) else None
        after = until(resumed, 90)
        emit('backend-restart', retained_events=len(before), progress_before=status.get('successful'),
             progress_after=after.get('successful'), original_evidence_unchanged=True)
        restarted = True
    if elapsed >= next_register:
        for ua in uas:
            ua.register()
        next_register = elapsed + 60
    available = plan()
    if len(available) < 5 and previous_full:
        gaps += 1
    previous_full = len(available) == 5
    if not available:
        started_fixture = call(API + '/fixture', {})
        if started_fixture['started']:
            provisions += 1
        until(lambda: len(plan()) == 5, 90)
        emit('media-recovered', provision=provisions)
    time.sleep(2)
final = events(job)
assert len({e['channelId'] for e in final}) == 5, 'Expected evidence from every registered fixture'
assert read_clip(original) == original_digest
emit('complete', events=len(final), cameras=5, gaps=gaps, original_evidence_unchanged=True)
