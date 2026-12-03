"""End-to-end exercise for a newly started isolated single-site test deployment."""
from datetime import datetime, timezone
import importlib.util
import json
import os
import time
import subprocess
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request
from uuid import uuid4

spec = importlib.util.spec_from_file_location('fixture_map', Path(__file__).with_name('map-position-e2e.py'))
maptest = importlib.util.module_from_spec(spec)
spec.loader.exec_module(maptest)
ROUTE = '/api/v1/synthetic-vision/tasks'
points = [(116.3971283,39.9165274),(116.3968011,39.9169062),(116.3945,39.9181),(116.3928,39.9174),(116.3906,39.9156)]
base='http://127.0.0.1:18181'
token = maptest.http('/auth/login', body={'username':'admin','password':os.environ['VOG_ADMIN_PASSWORD']})['accessToken']

def call(path, payload=None, bearer=token, key=None):
    headers = {'Content-Type':'application/json'}
    if bearer: headers['Authorization'] = 'Bearer '+bearer
    if key: headers['Idempotency-Key'] = key
    with maptest.NET.open(Request(base+path, headers=headers, data=json.dumps(payload).encode() if payload is not None else None),
                          timeout=10) as f:
        response = json.load(f)
        assert response['code'] == 0, (path, response)
        return response['data']

def wait(fn, cond, seconds):
    for i in range(seconds*2):
        value = fn()
        if cond(value): return value
        time.sleep(.5)
    raise AssertionError(value)

def at(sec=None):
    return datetime.fromtimestamp(time.time() if sec is None else sec, timezone.utc).isoformat()

def plan():
    with maptest.NET.open(Request('http://127.0.0.1:18889/task-fixture/plan',
             headers={'X-Vision-Token':os.environ['VOG_VISION_INTERNAL_TOKEN']},data=b'{}'),timeout=5) as response:
        return json.load(response)['units']

try:
    call(ROUTE,bearer=None)
    raise AssertionError('Anonymous task listing unexpectedly allowed')
except HTTPError as denied:
    assert denied.code in (401,403)
units = []
for n, point in zip(range(81,86),points,strict=True):
    device=f'340200000013200000{n}'
    channel=f'340200000013100000{n}'
    ua=maptest.UA(device)
    units.append(ua)
    ua.register()
    wait(lambda: call("/api/v1/device-map")["devices"],
         lambda visible: any(x["deviceId"] == device and x["status"] == 1 for x in visible), 12)
    body = f'''<?xml version="1.0" encoding="UTF-8"?>
<Response><CmdType>Catalog</CmdType><SN>100</SN><DeviceID>{device}</DeviceID><SumNum>1</SumNum>
<DeviceList Num="1"><Item><DeviceID>{channel}</DeviceID><Name>Fictional camera {n}</Name>
<Manufacturer>Fixture</Manufacturer><Model>FFmpeg</Model><Owner>Test</Owner><CivilCode>340200</CivilCode>
<ParentID>{device}</ParentID><Parental>0</Parental><SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay>
<Secrecy>0</Secrecy><Status>ON</Status></Item></DeviceList></Response>'''
    code, _, _ = ua.request('MESSAGE', body)
    assert code == 200
    ua.location(*point)
    wait(lambda: call("/api/v1/device-map")["devices"],
         lambda visible: any(x["deviceId"] == device and x.get("raw") == list(point) for x in visible), 12)
    time.sleep(.4)
print('Five REGISTER, Catalog, and MobilePosition exchanges acknowledged',flush=True)
assert call(ROUTE)['total'] == 0, 'Use an isolated new database, never production'
registered = call(ROUTE+'/channels')
assert len(registered)==5, registered
assert call(ROUTE+'/fixture',{})['running']
def ready():
    try: return plan()
    except (OSError, ValueError): return []
cameras = wait(ready, lambda p:len(p)==5,45)
print('Five independent FFmpeg streams confirmed by ZLM list',flush=True)
origin=time.time()
data={'template':'SINGLE_LIVE','detector':'SYNTHETIC_FACE','subject':'amber'}
key=uuid4().hex
single=call(ROUTE,data,key=key)['id']
assert call(ROUTE,data,key=key)['id']==single
terminal=('COMPLETED','PARTIAL_COMPLETED','FAILED','CANCELLED')
job=wait(lambda:call(f'{ROUTE}/{single}'),lambda x:x['state'] in terminal,45)
print('Single:',job,flush=True)
assert job['state']=='COMPLETED',job
batch=call(f'{ROUTE}/{single}/batch/{job["lastExecutionId"]}')
print('Single: five independently persisted verdicts',flush=True)
assert len(batch['results'])==5 and batch['summary']['errors']==0,batch
chosen=call(f'{ROUTE}/{single}/events')
print('Single: persisted original image/video references and event-time device coordinates',flush=True)
assert chosen and all(x['taskId']==single and x.get('position') and x.get('clip') for x in chosen),chosen

continuous=call(ROUTE,{'template':'CONTINUOUS_LIVE','detector':'SYNTHETIC_FACE','subject':'amber',
                     'scheduledStart':at(time.time()+2),'durationSeconds':70,'periodSeconds':5},key=uuid4().hex)['id']
browser = None
if os.getenv('VOG_LIVE_SMOKE_PATH'):
    browser = subprocess.Popen(['node', os.environ['VOG_LIVE_SMOKE_PATH']], env=dict(os.environ,VOG_LIVE_JOB=continuous))
job=wait(lambda:call(f'{ROUTE}/{continuous}'),lambda x:(x.get('successful') or 0)>=3,50)
if browser:
    assert browser.wait(timeout=100)==0, 'Live browser acceptance did not pass'
print('Continuous:',job,flush=True)
for i in range(10):
    try:
        stopped=call(f'{ROUTE}/{continuous}/stop',{})
        break
    except (AssertionError, HTTPError):
        time.sleep(.2)
else: raise AssertionError('stop failed')
assert stopped['state'] in ('CANCELLING','CANCELLED'),stopped
wait(lambda:call(f'{ROUTE}/{continuous}'),lambda x:x['state']=='CANCELLED',25)
events=call(f'{ROUTE}/{continuous}/events')
time.sleep(6)
assert call(f'{ROUTE}/{continuous}/events')==events
try:
    call(f'{ROUTE}/{single}/batch/{job["lastExecutionId"]}')
    raise AssertionError('Cross-task batch accessible')
except (AssertionError,HTTPError) as ex:
    assert str(ex)!='Cross-task batch accessible'
print('Continuous stopped and cross-task batch isolated',flush=True)
wait(ready, lambda p:not p,110)
window={'template':'ARCHIVE','detector':'SYNTHETIC_FACE','subject':'amber','begin':at(origin),'end':at(origin+88)}
archive=call(ROUTE,window,key=uuid4().hex)['id']
job=wait(lambda:call(f'{ROUTE}/{archive}'),lambda x:x['state'] in terminal,120)
print('Archive:',job,flush=True)
assert job['state']=='COMPLETED',job
archive_events=call(f'{ROUTE}/{archive}/events')
assert len({x['deviceId'] for x in archive_events})==5,archive_events
assert all(x['taskId']==archive and x.get('clip') for x in archive_events)
print('PASS: five positioned archive hits with original clips and offsets',flush=True)
scope={'template':'ARCHIVE','detector':'PERSON','begin':window['begin'],'end':window['end'],
       'channelIds':['34020000001310000081']}
person=call(ROUTE,scope,key=uuid4().hex)['id']
person_result=wait(lambda:call(f'{ROUTE}/{person}'),lambda x:x['state'] in terminal,60)
assert person_result['state']=='COMPLETED' and person_result['result']['processed']==1, person_result
detected=call(f'{ROUTE}/{person}/events')
assert detected and all(x['channelId']=='34020000001310000081' for x in detected),detected
print('PASS: independent YOLO task scoped to one registered fixture channel',flush=True)
