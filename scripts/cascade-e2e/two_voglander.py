"""Two independent real Voglander instances; this client performs only their management HTTP APIs."""
import json
import os
import sqlite3
import signal
import subprocess
import time
import xml.etree.ElementTree as ET
from urllib.request import Request, urlopen
from urllib.error import HTTPError, URLError

UPPER_SIP_IP=os.environ.get('CASCADE_UPPER_SIP_IP', '127.0.0.1')
LOWER_SIP_IP=os.environ.get('CASCADE_LOWER_SIP_IP', '127.0.0.1')
PARENT='34020000002000000099'
CHILD='34020000002000000098'
ALIAS='34020000001320000094'
SECRET='voglander-local-lab'
RUN=os.environ['CASCADE_RUN']

class Http:
    def __init__(self, port):
        self.root=f'http://127.0.0.1:{port}'
        self.token=None
    def api(self,p,method='GET',data=None):
        h={'Content-Type':'application/json'}
        if self.token: h['Authorization']='Bearer '+self.token
        body=json.dumps(data).encode() if data is not None else (b'' if method=='POST' else None)
        try:
            with urlopen(Request(self.root+p,data=body,headers=h,method=method),timeout=20) as r: out=json.load(r)
        except HTTPError as e:
            raise RuntimeError(f'{p}: HTTP {e.code}') from e
        if out.get('code')!=0: raise RuntimeError(f'{p}: {out.get("msg")}')
        return out.get('data')
    def login(self):
        self.token=self.api('/auth/login','POST',dict(username='admin',password=os.environ.get('LAB_PASSWORD','admin123')))['accessToken']

def emit(event, **data):
    print(json.dumps(dict(event=event,**data),ensure_ascii=False),flush=True)

def until(fn,description,seconds=30):
    end=time.monotonic()+seconds
    while time.monotonic()<end:
        val=fn()
        if val: return val
        time.sleep(.25)
    raise AssertionError(description)

def db(lane,q,*args):
    with sqlite3.connect(f'{RUN}/{lane}/vog.db') as c:
        return c.execute(q,args).fetchall()

def add_node(app, name, port):
    app.api('/api/v1/mediaNode/insert','POST',dict(serverId=name,name=name,host=f'http://127.0.0.1:{port}',secret=SECRET,enabled=True,hookEnabled=True,weight=1))

def media(port,app,stream=None):
    target=f'http://127.0.0.1:{port}/index/api/getMediaList?secret={SECRET}&app={app}'
    if stream:target+='&stream='+stream
    with urlopen(target,timeout=4) as response:
        payload = json.load(response)
    if payload.get('code') != 0:
        raise RuntimeError(f'ZLM media list returned code {payload.get("code")}')
    return payload.get('data') or []

def wait_media(port, app, stream, active, description, seconds):
    # During async ZLM teardown a read can time out. Failed reads are not evidence
    # of a released stream: only a successful, empty API response is.
    def expected_state():
        try:
            return bool(media(port, app, stream)) == active
        except (TimeoutError, URLError, RuntimeError):
            return False
    until(expected_state, description, seconds)

def camera_ptz_status():
    # Independent read-only assertion: no control command is sent directly to the simulator.
    xml = b'<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:p="http://www.onvif.org/ver20/ptz/wsdl"><s:Body><p:GetStatus><p:ProfileToken>main</p:ProfileToken></p:GetStatus></s:Body></s:Envelope>'
    req = Request('http://127.0.0.1:38093/onvif/ptz_service', data=xml,
                  headers={'Content-Type': 'application/soap+xml'})
    with urlopen(req, timeout=2) as response:
        root = ET.fromstring(response.read())
    return (float(root.find('.//{*}Position/{*}PanTilt').get('x')),
            root.findtext('.//{*}MoveStatus/{*}PanTilt'))

def camera_operations():
    from pathlib import Path
    log = Path(RUN, 'lower/fixture-camera.log').read_text()
    return [op for line in log.splitlines() if line.startswith('{')
            if (op := json.loads(line).get('operation'))]

def provision_synthetic_camera_trust(camera):
    body = b'<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:d="http://www.onvif.org/ver10/device/wsdl"><s:Body><d:GetDeviceInformation/></s:Body></s:Envelope>'
    with urlopen(Request(camera['address'], data=body, headers={'Content-Type': 'application/soap+xml'}), timeout=2) as reply:
        identity = ET.fromstring(reply.read())
    vendor = identity.findtext('.//{*}Manufacturer').strip().lower()
    serial = identity.findtext('.//{*}SerialNumber').strip()
    assert vendor and serial
    with sqlite3.connect(f'{RUN}/lower/vog.db') as db:
        db.execute('INSERT INTO tb_onvif_credential_trust (camera_id,node_id,endpoint,vendor,serial_number) VALUES (?,?,?,?,?)',
                   (camera['id'], camera['node'], camera['address'], vendor, serial))

def verify_profile_g(upper, camera):
    from pathlib import Path
    provision_synthetic_camera_trust(camera)
    base=dict(deviceId=CHILD,channelId=ALIAS)
    def clock(hour_minute, offset='00'):
        return dict(startTime=f"2026-06-01T08:{hour_minute}:{offset}",endTime=f"2026-06-01T08:{hour_minute}:05")
    dialogs, streams = set(), set()
    for minute, offset, color in [('01','00','red'),('01','02','green'),('06','00','blue')]:
        selected=clock(minute, offset)
        items=upper.api('/api/v1/playback/records','POST',dict(**base,**selected))
        assert len(items)==1 and items[0]['deviceId']==ALIAS,items
        assert items[0].get('startTime')==selected['startTime'] and items[0].get('endTime')==selected['endTime'],items
        emit('profile_g_recordinfo',selected=selected,count=len(items))
        response=upper.api('/api/v1/playback/start','POST',dict(**base,**selected,streamMode='UDP'))
        stream=response['streamId']
        dialog=response['callId']
        assert dialog and dialog not in dialogs and stream not in streams, 'Playback did not open a fresh dialog'
        dialogs.add(dialog)
        streams.add(stream)
        emit('profile_g_upper_play_requested',color=color,stream=stream,freshDialog=True,window=selected)
        try:
            until(lambda:media(19082,'rtp',stream),'Upper ZLM did not receive archive RTP',15)
            assert media(18082,'onvif-cascade-archive'), 'No lower archive source'
            address=f'http://127.0.0.1:19082/rtp/{stream}.live.flv'
            out=subprocess.run(['ffmpeg','-v','error','-probesize','2048','-analyzeduration','250000','-rw_timeout','3000000','-i',address,
                '-frames:v','1','-vf','scale=1:1','-pix_fmt','rgb24','-f','rawvideo','-'],
                capture_output=True,timeout=12,check=True).stdout
            rgb=list(out)
            primary={'red':0,'green':1,'blue':2}[color]
            assert len(rgb)==3 and rgb[primary]>180 and all(
                value<60 for i,value in enumerate(rgb) if i!=primary),rgb
            emit('profile_g_upper_archive_decoded',color=color,rgb=rgb)
            if color=='red' and os.getenv('CASCADE_VALIDATE_ONVIF_INFO_REJECTION')=='true':
                try: upper.api('/api/v1/playback/control','POST',dict(streamId=stream,action='PLAY_RESUME'))
                except RuntimeError as exc:
                    assert '不支持同会话控制' in str(exc),str(exc)
                    assert media(19082,'rtp',stream),'Unsupported action unexpectedly closed ONVIF archive'
                    emit('profile_g_same_dialog_control_explicitly_unsupported',status=501,unchangedMedia=True)
                else: raise AssertionError('ONVIF control returned success without an implementation')

        finally:
            upper.api('/api/v1/playback/stop','POST',dict(streamId=stream))
        wait_media(19082, 'rtp', stream, False, 'Upper did not release archive', 20)
        wait_media(18082, 'onvif-cascade-archive', None, False, 'Lower did not release archive', 20)
    items=upper.api('/api/v1/playback/records','POST',dict(**base,**clock('20')))
    assert items==[],items
    try:
        upper.api('/api/v1/playback/start','POST',dict(**base,**clock('20'),streamMode='UDP'))
    except RuntimeError:
        assert not media(18082,'onvif-cascade-archive'), 'An empty archive started media'
        assert not media(18082,'onvif-preview'), 'An empty archive fell back to the live ONVIF source'
        emit('profile_g_empty_playback_rejected')
    else:
        raise AssertionError('Playback with no archive returned success')
    events=[json.loads(line) for line in Path(RUN,'lower/profileg-wire.jsonl').read_text().splitlines()]
    play=[e for e in events if e['method']=='PLAY']
    expected=['clock=20260601T080100Z-20260601T080105Z',
              'clock=20260601T080102Z-20260601T080105Z',
              'clock=20260601T080600Z-20260601T080605Z']
    assert [row['utcWindow'] for row in play]==expected and all(row['requireReplay'] for row in play),events
    assert sum(row['method']=='TEARDOWN' for row in events)==3,events
    emit('profile_g_segments_seek_and_empty_verified',plays=3,teardown=3,seekWindow=expected[1],missing=[])

def verify_cascade_ptz(upper, camera):
    before, state = camera_ptz_status()
    assert state == 'IDLE'
    def moving():
        pose = camera_ptz_status()
        return pose if pose[0] > before + .001 and pose[1] == 'MOVING' else None
    args = dict(deviceId=CHILD, channelId=ALIAS)
    upper.api('/api/v1/ptz/control', 'POST', dict(**args, command='RIGHT', speed=40))
    time.sleep(.8)
    assert 'ContinuousMove' not in camera_operations() and camera_ptz_status() == (before, 'IDLE')
    emit('untrusted_onvif_did_not_operate_camera')
    # Provision out-of-band authorization for this known synthetic camera in the disposable LOWER site.
    # This is fixture setup, not a claim that the verification exercised discovery/approval or credentials.
    body = b'<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:d="http://www.onvif.org/ver10/device/wsdl"><s:Body><d:GetDeviceInformation/></s:Body></s:Envelope>'
    with urlopen(Request(camera['address'], data=body, headers={'Content-Type': 'application/soap+xml'}), timeout=2) as reply:
        identity = ET.fromstring(reply.read())
    vendor = identity.findtext('.//{*}Manufacturer').strip().lower()
    serial = identity.findtext('.//{*}SerialNumber').strip()
    assert vendor and serial
    with sqlite3.connect(f'{RUN}/lower/vog.db') as db:
        db.execute('INSERT INTO tb_onvif_credential_trust (camera_id,node_id,endpoint,vendor,serial_number) VALUES (?,?,?,?,?)',
                   (camera['id'], camera['node'], camera['address'], vendor, serial))
    emit('lab_camera_trust_provisioned')
    upper.api('/api/v1/ptz/control', 'POST', dict(**args, command='RIGHT', speed=40))
    moved, _ = until(moving, 'Authenticated cascade PTZ did not change simulator position', 10)
    upper.api('/api/v1/ptz/stop', 'POST', args)
    def stopped():
        pose = camera_ptz_status()
        return pose if pose[1] == 'IDLE' and 'Stop' in camera_operations() else None
    final, _ = until(stopped, 'Simulator did not receive cascade SOAP Stop', 10)
    time.sleep(.35)
    assert camera_ptz_status() == (final, 'IDLE'), 'PTZ state changed after stop'
    ops = camera_operations()
    assert ops.count('ContinuousMove') == 1 and ops.count('Stop') == 1, ops
    emit('cascade_onvif_ptz_verified', before=before, moving=moved, stopped=final,
         actualOperations=['ContinuousMove', 'Stop'], stopState='IDLE')
    try:
        upper.api('/api/v1/ptz/control','POST',dict(deviceId=CHILD, channelId='34020000001320000999',command='RIGHT',speed=40))
    except RuntimeError:
        pass
    time.sleep(.6)
    after = camera_operations()
    assert after.count('ContinuousMove') == 1 and after.count('Stop') == 1, after
    assert camera_ptz_status() == (final, 'IDLE')
    emit('unmapped_ptz_did_not_operate_camera')

def verify_native_ptz(upper, lower):
    from pathlib import Path
    device, channel, alias = ('34020000001320000091', '34020000001320000092', '34020000001320000095')
    until(lambda:db('lower','SELECT 1 FROM tb_device_channel WHERE device_id=? AND channel_id=?',device,channel),
          'Separate native GB camera did not register and advertise its channel')
    lower.api('/api/v1/cascade/channel','POST',dict(platformId=PARENT,localDeviceId=device,
              localChannelId=channel,cascadeChannelId=alias,cascadeName='Native GB fixture'))
    upper.api('/api/v1/device-cmd/query-catalog','POST',dict(deviceId=CHILD))
    until(lambda:db('upper','SELECT 1 FROM tb_device_channel WHERE device_id=? AND channel_id=?',CHILD,alias),
          'Native GB channel did not reach upper Catalog')
    assert alias != channel and channel != device
    emit('native_gb_catalog', device=device, channel=channel, alias=alias)
    def find_state(wanted):
        for line in Path(RUN,'lower/gb-camera.jsonl').read_text().splitlines():
            row=json.loads(line)
            if row.get('event')=='gb_camera_ptz_state' and row.get('moving') is wanted:
                return row
    args=dict(deviceId=CHILD,channelId=alias)
    upper.api('/api/v1/ptz/control','POST',dict(**args,command='RIGHT',speed=40))
    move=until(lambda:find_state(True),'Native camera did not decode an addressed valid pan command',8)
    upper.api('/api/v1/ptz/stop','POST',args)
    stop=until(lambda:find_state(False),'Native camera did not decode an addressed valid stop command',8)
    assert move['target']==stop['target']==channel
    emit('native_gb_cascade_ptz_verified', move=move, stop=stop)
    if os.environ.get('CASCADE_RECORD_VERIFY') != 'true':
        return
    from concurrent.futures import ThreadPoolExecutor
    def recordings(hour):
        return upper.api('/api/v1/playback/records','POST',dict(deviceId=CHILD,channelId=alias,
            startTime=f'2026-12-05T{hour}:00:00',endTime=f'2026-12-05T{hour}:20:00'))
    with ThreadPoolExecutor(max_workers=2) as pool:
        titles = pool.submit(recordings, 10)
        missing = pool.submit(recordings, 11)
        items, empty = titles.result(), missing.result()
    assert len(items)==1 and items[0]['name']=='Cascade fixture segment' and items[0]['deviceId']==alias, items
    assert empty == [], empty
    traces=[json.loads(line) for line in Path(RUN,'lower/gb-camera.jsonl').read_text().splitlines()]
    queries=[row for row in traces if row.get('event')=='record_query']
    assert len(queries)==2 and all(row['target']==channel for row in queries), queries
    assert len(set(row['sn'] for row in queries))==2, queries
    emit('native_gb_cascade_recordinfo_verified', alias=alias, localChannel=channel, queries=2,
         testedParallel=True, records=items, empty=empty)


def verify_unsupported_onvif_guard(upper):
    from concurrent.futures import ThreadPoolExecutor
    def reject(armed, alias, message):
        try:
            upper.api('/api/v1/device-cmd/guard','POST',dict(deviceId=CHILD,channelId=alias,armed=armed))
        except RuntimeError as error:
            assert message in str(error), str(error)
            return
        raise AssertionError('An unsupported Guard request was reported as executed')
    before=camera_operations()
    with ThreadPoolExecutor(max_workers=2) as pool:
        arming=pool.submit(reject, True, ALIAS, '下级返回布防/撤防执行失败')
        disarming=pool.submit(reject, False, ALIAS, '下级返回布防/撤防执行失败')
        arming.result()
        disarming.result()
    reject(True, '34020000001320000999', '设备通道不可用')
    assert camera_operations() == before, 'Guard called the ONVIF simulator'
    emit('cascade_onvif_guard_explicit_negative_verified', cases=['SetGuard','ResetGuard'],
         unmappedRejectedByUpper=True, simulatorCallCount=0, reportedExecuted=False)

def verify_regional(upper, lower, camera, asset):
    root = '/api/v1/media-orchestration'
    native, native_channel, native_alias = '34020000001320000091', '34020000001320000092', '34020000001320000095'
    add_node(lower, 'zlm-west', 20082)
    # Node-health integration is managed externally on this baseline. Observe the real
    # media processes first, then publish their READY status through the admin API.
    with urlopen(f'http://127.0.0.1:20082/index/api/getServerConfig?secret={SECRET}', timeout=4) as ready:
        assert json.load(ready)['code'] == 0
    for node in ('zlm-lab','zlm-west'):
        lower.api(f'/api/v1/mediaNode/updateStatus/{node}?status=1','PUT')
    until(lambda:db('lower','SELECT 1 FROM tb_device_channel WHERE device_id=? AND channel_id=?',native,native_channel),
          'Native fixture did not register its channel')
    wait_media(18082,'live','talk_fixture_video',True,'Native fixture test picture did not start',20)
    lower.api('/api/v1/cascade/channel','POST',dict(platformId=PARENT,localDeviceId=native,localChannelId=native_channel,
        cascadeChannelId=native_alias,cascadeName='Native GB via lower Voglander'))
    upper.api('/api/v1/device-cmd/query-catalog','POST',dict(deviceId=CHILD))
    until(lambda:db('upper','SELECT 1 FROM tb_device_channel WHERE device_id=? AND channel_id=?',CHILD,native_alias),
          'Upper does not have native channel mapping')
    fresh = lower.api(root+'/topology')
    assert fresh['revision'] == 0 and not fresh['dispatchEnabled']
    operations=['GB_RECEIVE','ONVIF_PULL','GB_SEND']
    config=dict(**fresh)
    config.update(dispatchEnabled=True,deviceRegions={asset:'east',native:'east'},fallbacks={'east':['west']},
        nodes={'zlm-lab':dict(region='east',capacity=1,draining=False,operations=operations),
               'zlm-west':dict(region='west',capacity=2,draining=False,operations=operations)})
    saved=lower.api(root+'/topology','PUT',config)
    assert saved['revision']==1 and lower.api(root+'/topology')==saved
    try:
        lower.api(root+'/topology','PUT',config)
    except RuntimeError as ex:
        assert '刷新' in str(ex), str(ex)
    else:
        raise AssertionError('Stale topology overwrote persisted policy')
    lower.api(root+'/status')  # authenticated in this fixture
    until(lambda: lower.api(root+f'/plan?deviceId={asset}')['decision']['nodeId']=='zlm-lab',
          'Authenticated east readiness did not arrive',18)
    local=lower.api(f"/api/v1/onvif/devices/{camera['id']}/preview",'POST',dict(profile='main'))
    assert local['node']=='zlm-lab',local
    wait_media(18082,'onvif-preview',local['stream'],True,'Default local ONVIF preview has no frames',20)
    look=lower.api(root+f'/plan?deviceId={asset}&platformId={PARENT}&channelId={asset}')
    assert look['decision']['nodeId']=='zlm-west' and look['decision']['reason']=='POLICY_FALLBACK',look
    emit('regional_local_then_capacity_fallback',local='zlm-lab',fallback='zlm-west',reason='AT_CAPACITY')
    opened=[]
    decoded=[]
    try:
        for alias, device, app in ((ALIAS,asset,'onvif-preview'),(native_alias,native,'rtp')):
            response=upper.api('/api/v1/live/start','POST',dict(deviceId=CHILD,channelId=alias,streamMode='UDP'))
            stream=response['streamId']
            opened.append(stream)
            route=next(row for row in lower.api(root+'/allocations') if row['deviceId']==device and 'GB_SEND' in row['operation'])
            assert route['nodeId']=='zlm-west' and route['reason']=='POLICY_FALLBACK',route
            assert set(route['operation'].split('+'))=={'GB_SEND','ONVIF_PULL' if device==asset else 'GB_RECEIVE'},route
            lower_stream=route['leaseId'].removeprefix('onvif:')
            wait_media(20082,app,lower_stream,True,'Selected west node did not receive the stream',12)
            assert not media(18082,app,lower_stream), 'Fallback source appeared on east'
            address=f'rtsp://127.0.0.1:19554/rtp/{stream}'
            result=subprocess.run(['ffmpeg','-threads','1','-rtsp_transport','tcp','-v','error','-probesize','2048',
                '-analyzeduration','250000','-i',address,'-frames:v','10','-f','framemd5','-'],
                capture_output=True,text=True,timeout=18,check=True).stdout
            assert sum(1 for line in result.splitlines() if line and not line.startswith('#'))==10
            decoded.append((device,app,lower_stream))
            emit('regional_cascade_frames',alias=alias,operations=route['operation'],region=route['region'],
                 selected=route['nodeId'],frames=10)
        config=dict(saved)
        config['fallbacks']={}
        config['nodes']={key:dict(value,draining=True) for key,value in saved['nodes'].items()}
        changed=lower.api(root+'/topology','PUT',config)
        assert changed['revision']==2
        events=lower.api(root+'/audit')
        assert events[0]['revision']==2 and events[0]['operator']=='1',events
        assert len(lower.api(root+'/allocations'))==3
        for _,app,stream in decoded: assert media(20082,app,stream)
        # Draining nodes remain attached to old sessions while new sessions fail closed.
        try:
            lower.api(f"/api/v1/onvif/devices/{camera['id']}/preview",'POST',dict(profile='main'))
        except RuntimeError as ex:
            assert '503' in str(ex) or '媒体节点' in str(ex)
        else:
            raise AssertionError('Draining-only topology admitted a new preview')
        assert len(lower.api(root+'/allocations'))==3
        emit('regional_policy_change_pins_active_and_rejects_new',revision=2,active=3,auditEvents=len(events))
    finally:
        for stream in opened: upper.api('/api/v1/live/stop','POST',dict(streamId=stream))
        lower.api(f"/api/v1/onvif/devices/{camera['id']}/preview/{local['stream']}",'DELETE')
    for _,app,stream in decoded:
        wait_media(20082, app, stream, False, 'West did not release the pinned fallback source', 80)
    for stream in opened:
        wait_media(19082,'rtp',stream,False,'Upper media not released',80)
    until(lambda:not lower.api(root+'/allocations'),'Leases not released after policy update',20)
    emit('regional_original_nodes_released',upper=True,east=True,west=True,remaining=0)

def verify_regional_health(upper, lower, camera, asset):
    root = '/api/v1/media-orchestration'
    preview = f"/api/v1/onvif/devices/{camera['id']}/preview"
    add_node(lower, 'zlm-west', 20082)
    operations = ['GB_RECEIVE', 'ONVIF_PULL', 'GB_SEND']
    saved = lower.api(root+'/topology', 'PUT', dict(revision=0, dispatchEnabled=True,
        deviceRegions={asset:'east'}, fallbacks={'east':['west']}, nodes={
            'zlm-lab':dict(region='east', capacity=2, draining=False, operations=operations),
            'zlm-west':dict(region='west', capacity=2, draining=False, operations=operations)}))
    def decision():
        return lower.api(root+f'/plan?deviceId={asset}&platformId={PARENT}&channelId={asset}')['decision']
    until(lambda: decision()['nodeId']=='zlm-lab', 'Authenticated east readiness missing', 18)
    test = lower.api(preview,'POST',dict(profile='main'))
    assert test['node']=='zlm-lab'
    wait_media(18082,'onvif-preview',test['stream'],True,'East media absent',18)
    lower.api(f"{preview}/{test['stream']}",'DELETE')
    east_pid=int(os.environ['CASCADE_EAST_ZLM_PID'])
    west_id=west_stream=east=log=restarted=None
    try:
        begun=time.monotonic()
        os.kill(east_pid,signal.SIGTERM)
        until(lambda:not os.path.exists(f'/proc/{east_pid}'),'East ZLM did not exit',10)
        until(lambda:decision()['nodeId']=='zlm-west','Lost ZLM not excluded',12)
        emit('regional_node_process_loss',elapsedMs=round((time.monotonic()-begun)*1000),
             exited=True,reason=decision()['reason'])
        blocked=lower.api(root+'/topology','PUT',dict(saved,fallbacks={}))
        assert decision()['nodeId'] is None
        try:
            lower.api(preview,'POST',dict(profile='main'))
            raise AssertionError('Unapproved fallback was admitted')
        except RuntimeError as error:
            assert 'HTTP 503' in str(error),str(error)
        assert not lower.api(root+'/allocations')
        lower.api(root+'/topology','PUT',dict(blocked,fallbacks={'east':['west']}))
        west_id=upper.api('/api/v1/live/start','POST',dict(deviceId=CHILD,channelId=ALIAS,streamMode='UDP'))['streamId']
        west_lease=next(item for item in lower.api(root+'/allocations') if item['nodeId']=='zlm-west')
        west_stream=west_lease['leaseId'].removeprefix('onvif:')
        wait_media(20082,'onvif-preview',west_stream,True,'West did not pull while east was down',18)
        address=f'rtsp://127.0.0.1:19554/rtp/{west_id}'
        frames=subprocess.run(['ffmpeg','-threads','1','-rtsp_transport','tcp','-v','error','-probesize','2048',
            '-analyzeduration','250000','-i',address,'-frames:v','10','-f','framemd5','-'],
            check=True,capture_output=True,text=True,timeout=18).stdout
        assert sum(1 for line in frames.splitlines() if line and not line.startswith('#'))==10
        emit('regional_pinned_fallback_decode',frames=10,node='zlm-west',unapprovedFallbackRejected=True)
        begun=time.monotonic()
        log=open(f'{RUN}/lower/media-restarted.log','w')
        restarted=subprocess.Popen([os.environ['ZLM_BIN'],'-c',f'{RUN}/lower/zlm.ini','-t','2','--affinity=0'],
            stdout=log,stderr=subprocess.STDOUT)
        until(lambda:decision()['nodeId']=='zlm-lab','New east ZLM did not recover routing',12)
        assert restarted.pid != east_pid and restarted.poll() is None
        assert media(20082,'onvif-preview',west_stream)
        assert any(item['leaseId']==west_lease['leaseId'] and item['nodeId']=='zlm-west'
                   for item in lower.api(root+'/allocations'))
        east=lower.api(preview,'POST',dict(profile='main'))
        assert east['node']=='zlm-lab'
        wait_media(18082,'onvif-preview',east['stream'],True,'Recovered east could not establish stream',18)
        emit('regional_node_restart',elapsedMs=round((time.monotonic()-begun)*1000),
             existingWestPinned=True,newEastOnline=True,newProcess=True)
    except Exception as failure:
        print(f'regional fault phase failed: {type(failure).__name__}: {failure}', flush=True)
        raise
    finally:
        try:
            if east: lower.api(f"{preview}/{east['stream']}",'DELETE')
            if west_id:
                upper.api('/api/v1/live/stop','POST',dict(streamId=west_id))
                if west_stream:
                    wait_media(20082,'onvif-preview',west_stream,False,'West did not release',80)
            if west_id and east:
                until(lambda:not lower.api(root+'/allocations'),'Final leases not released',15)
                emit('regional_fault_test_released',remaining=0)
        finally:
            if restarted:
                restarted.terminate()
                try: restarted.wait(timeout=8)
                except subprocess.TimeoutExpired: restarted.kill(); restarted.wait()
            if log: log.close()


def verify_archive_window(upper,lower):
    from pathlib import Path
    device,channel,alias='34020000001320000091','34020000001320000092','34020000001320000095'
    for color in ('red','blue'):
        wait_media(18082,'live','archive_'+color,True,'Synthetic archive source missing',15)
    until(lambda:db('lower','SELECT 1 FROM tb_device WHERE device_id=?',device),'Native recorder did not register')
    lower.api('/api/v1/device-cmd/query-catalog','POST',dict(deviceId=device))
    until(lambda:db('lower','SELECT 1 FROM tb_device_channel WHERE device_id=? AND channel_id=?',device,channel),
          'Native registrar did not learn channel')
    lower.api('/api/v1/cascade/channel','POST',dict(platformId=PARENT,localDeviceId=device,
              localChannelId=channel,cascadeChannelId=alias,cascadeName='Strict archive fixture'))
    upper.api('/api/v1/device-cmd/query-catalog','POST',dict(deviceId=CHILD))
    until(lambda:db('upper','SELECT 1 FROM tb_device_channel WHERE device_id=? AND channel_id=?',CHILD,alias),
          'Native archive alias did not reach upper registrar')
    evidence=Path(RUN,'lower/gb-camera.jsonl')
    def rows(kind):
        return [row for line in evidence.read_text().splitlines() if line.startswith('{')
                and (row:=json.loads(line)).get('event')==kind]
    def playback(minute,**kw):
        return dict(deviceId=CHILD,channelId=alias,streamMode='UDP',
                    startTime=f'2026-12-05T10:{minute}:00',endTime=f'2026-12-05T10:{minute}:40',**kw)
    for idx,(minute,color) in enumerate([('00','red'),('01','blue')]):
        try:
            opened=upper.api('/api/v1/playback/start','POST',playback(minute))
        except RuntimeError:
            observed=rows('gb_playback_invite')
            if observed:
                row=observed[-1]; emit('archive_actual_rejected',window=row['window'],uri=row['sdpUri'],
                                       addressedToChannel=row['channelAddressed'])
            raise
        stream=opened['streamId']
        try:
            row=until(lambda:rows('gb_playback_invite')[idx:] or None,'No recorder INVITE',10)[0]
            assert row['channelAddressed'] and row['sdpUri'].split(':')[0]==channel,row
            expected=4005453600+idx*60
            assert row['window']==f'{expected} {expected+40}',row
            address=f'http://127.0.0.1:19082/rtp/{stream}.live.flv'
            media_bytes=subprocess.run(['ffmpeg','-nostdin','-v','error','-rw_timeout','3000000','-i',address,
              '-frames:v','1','-vf','scale=1:1','-pix_fmt','rgb24','-f','rawvideo','-'],
              capture_output=True,timeout=12,check=True).stdout
            rgb=list(media_bytes); i=0 if color=='red' else 2
            assert len(rgb)==3 and rgb[i]>160 and all(n<65 for j,n in enumerate(rgb) if j!=i),rgb
            emit('native_archive_window_channel_and_media',window=row['window'],channel=channel,
                 alias=alias,expectedColor=color,rgb=rgb)
        finally:
            upper.api('/api/v1/playback/stop','POST',dict(streamId=stream))
        wait_media(19082,'rtp',stream,False,'Upper RTP did not clean up',20)
        wait_media(18082,'rtp',None,False,'Lower RTP did not clean up',20)
    assert len({r['call'] for r in rows('gb_playback_invite')})==2
    until(lambda: {r.get('source') for r in rows('gb_archive_relay_bye')} >= {'archive_red','archive_blue'},
          'Both downstream BYE did not reach the native recorder',10)
    emit('native_archive_both_dialogs_and_rtp_cleaned')
    before=len(rows('gb_playback_invite'))
    try:
        upper.api('/api/v1/playback/start','POST',playback('15'))
    except RuntimeError:
        rejected=rows('gb_archive_fixture_rejected')
        assert rejected and rejected[-1]['reason']=='no_recording_in_window',rejected
        assert len(rows('gb_playback_invite'))==before+1
        assert not media(19082,'rtp') and not media(18082,'rtp')
        emit('native_archive_empty_window_rejected_without_live_fallback')
    else:
        raise AssertionError('No-recording window falsely reported playback success')

def verify_archive_controls(upper):
    from pathlib import Path
    trace=Path(RUN,'lower/gb-camera.jsonl')
    def rows(kind):
        return [r for line in trace.read_text().splitlines()
                if line.startswith('{') and (r:=json.loads(line)).get('event')==kind]
    calls_before=len(rows('gb_playback_invite'))
    started=[]
    def control(stream,action,value=None):
        req=dict(streamId=stream,action=action)
        if value is not None:req['param']=value
        return upper.api('/api/v1/playback/control','POST',req)
    try:
        for minute in ['00','01']:
            r=upper.api('/api/v1/playback/start','POST',dict(deviceId=CHILD,channelId='34020000001320000095',
                startTime=f'2026-12-05T10:{minute}:00',endTime=f'2026-12-05T10:{minute}:40',streamMode='UDP'))
            started.append(r['streamId'])
        local=rows('gb_playback_invite')[calls_before:]
        assert len(local)==2 and local[0]['call']!=local[1]['call']
        first,other=(x['call'] for x in local)
        baseline=len(rows('gb_archive_control_applied'))
        assert control(started[0],'PLAY_RESUME') is True
        assert control(started[0],'PLAY_NOW') is True
        assert control(started[0],'PLAY_RANGE','7') is True
        assert control(started[0],'PLAY_SPEED','2') is True
        done=rows('gb_archive_control_applied')[baseline:]
        assert len(done)==4 and {r['call'] for r in done}=={first}, done
        assert done[0]['state']['paused'] and not done[1]['state']['paused']
        assert done[2]['state']['seek']==7 and done[3]['state']['scale']==2
        assert all(r['source']=='archive_red' for r in done)
        try: control(started[0],'PLAY_SPEED','4')
        except RuntimeError as exc:
            assert '488' in str(exc), str(exc)
            assert rows('gb_archive_control_rejected')[-1]['call']==first
        else: raise AssertionError('Recorder rejected speed but management API returned success')
        # A failing non-INVITE request must not destroy the established streaming dialog.
        assert control(started[0],'PLAY_SPEED','2') is True
        try: control(started[0],'PLAY_SPEED','6')
        except RuntimeError as exc:
            assert '504' in str(exc) and rows('gb_archive_control_ignored')[-1]['call']==first, str(exc)
        else: raise AssertionError('Unanswered operation was reported as successful')
        assert control(started[0],'PLAY_NOW') is True
        assert not any(r['call']==other for r in rows('gb_archive_control_applied')[baseline:])
        assert media(19082,'rtp',started[1])
        emit('native_archive_control_same_dialog',operations=[{k:v for k,v in r.items() if k!='call'} for r in done],
             otherSessionUnaffected=True,deviceRejectionSurfaced=488,deviceTimeoutSurfaced=504,remainedUsable=True)
    finally:
        for stream in started: upper.api('/api/v1/playback/stop','POST',dict(streamId=stream))
    for stream in started: wait_media(19082,'rtp',stream,False,'Upper RTP not released after controls',20)

def main():
    upper=Http(19181); lower=Http(18181)
    upper.login(); lower.login()
    add_node(upper,'zlm-upper',19082); add_node(lower,'zlm-lab',18082)
    strict=os.getenv('CASCADE_VALIDATE_ARCHIVE_WINDOW')=='true'
    if not strict:
        until(lambda:media(int(os.getenv('CASCADE_FIXTURE_MEDIA_PORT','18082')),'live','onvif-fixture'),'ONVIF camera synthetic source is available')
        camera=lower.api('/api/v1/onvif/devices','POST',dict(name='Two-level ONVIF fixture',node='zlm-lab',address='http://127.0.0.1:38093/onvif/device_service'))
        asset='onvif-'+camera['id']
    base='/api/v1/cascade/platform'
    row=lower.api(base,'POST',dict(platformId=PARENT,platformIp=UPPER_SIP_IP,platformDomain=UPPER_SIP_IP,platformPort=25060,username=CHILD,password=os.environ['CASCADE_TEST_PASSWORD'],localClientId=CHILD,localIp=LOWER_SIP_IP,localPort=5061,keepaliveInterval=4,registerExpires=3600,transport='UDP',charset='UTF-8'))
    if not strict:
        lower.api('/api/v1/cascade/channel','POST',dict(platformId=PARENT,localDeviceId=asset,localChannelId=asset,cascadeChannelId=ALIAS,cascadeName='ONVIF via lower Voglander'))
    lower.api(f'{base}/{row}/enable','POST')
    until(lambda:db('upper','SELECT 1 FROM tb_device WHERE device_id=?',CHILD),'Upper Voglander did not register lower')
    until(lambda:db('lower','SELECT 1 FROM tb_cascade_platform WHERE platform_id=? AND register_status=1',PARENT),'Lower registration status is not online')
    emit('two_voglander_registered',upper=PARENT,lower=CHILD,upperSipAddress=UPPER_SIP_IP,lowerSipAddress=LOWER_SIP_IP)
    if strict:
        verify_archive_window(upper,lower)
        if os.getenv('CASCADE_VALIDATE_ARCHIVE_INFO')=='true':
            verify_archive_controls(upper)
        return
    # Initial Catalog is a normal server operation; no writes or seeding in the upper DB.
    upper.api('/api/v1/device-cmd/query-catalog','POST',dict(deviceId=CHILD))
    until(lambda:db('upper','SELECT 1 FROM tb_device_channel WHERE device_id=? AND channel_id=?',CHILD,ALIAS),'Upper Voglander did not persist mapped channel from SIP Catalog')
    emit('two_voglander_catalog',mapping=ALIAS)
    if os.environ.get('CASCADE_REGIONAL_VERIFY') == 'true':
        if os.getenv("CASCADE_REGIONAL_HEALTH_VERIFY") == "true":
            verify_regional_health(upper,lower,camera,asset)
        else:
            verify_regional(upper,lower,camera,asset)
        return
    if os.environ.get('CASCADE_PROFILEG_VERIFY') == 'true':
        if os.getenv("CASCADE_PROFILEG_CONTROL_VERIFY") == "true":
            import sys
            import profile_g_controls
            profile_g_controls.verify(sys.modules[__name__], upper, camera)
        else:
            verify_profile_g(upper,camera)
        return
    if os.environ.get('CASCADE_GUARD_VERIFY') == 'true':
        verify_unsupported_onvif_guard(upper)
    if os.environ.get('CASCADE_PTZ_VERIFY') == 'true':
        verify_cascade_ptz(upper, camera)
    if os.environ.get('CASCADE_NATIVE_FIXTURE'):
        verify_native_ptz(upper, lower)
        if os.environ.get('CASCADE_MEDIA_VERIFY') != 'true':
            return
    if os.environ.get('CASCADE_CONTROL_PROBE') == 'true':
        for name, endpoint, data in [
            ('PTZ', '/api/v1/ptz/control', dict(deviceId=CHILD, channelId=ALIAS, command='RIGHT', speed=40)),
            ('PTZ_STOP', '/api/v1/ptz/stop', dict(deviceId=CHILD, channelId=ALIAS)),
            ('GUARD', '/api/v1/device-cmd/guard', dict(deviceId=CHILD,armed=True)),
        ]:
            try:
                result=upper.api(endpoint,'POST',data)
                emit('upper_control_api',case=name,reportedSuccess=bool(result))
            except RuntimeError as ex:
                emit('upper_control_api',case=name,reportedSuccess=False,reason=str(ex))
            time.sleep(.65)
        time.sleep(1)
        from pathlib import Path
        camera_log=Path(RUN,'lower/fixture-camera.log').read_text()
        soap=[json.loads(l).get('operation') for l in camera_log.splitlines() if l.startswith('{')]
        emit('onvif_commands_seen',operations=[x for x in soap if x])
        return
    if os.environ.get('CASCADE_BROWSER_ONLY') == 'true':
        return
    if os.environ.get('CASCADE_RECOVERY_VERIFY') == 'true':
        verify_reconnect(upper)
    verify_live(upper)

def verify_reconnect(upper):
    from pathlib import Path
    log_path = Path(RUN, 'lower', 'home', 'logs', 'voglander', 'voglander-info.log')
    upper_pid = int(os.environ['CASCADE_UPPER_PID'])
    def register_status():
        return db('lower', 'SELECT register_status FROM tb_cascade_platform WHERE platform_id=?', PARENT)[0][0]
    verify_live(upper)
    baseline = log_path.read_text().count('级联注册成功:')
    then = time.monotonic()
    os.kill(upper_pid, signal.SIGSTOP)
    try:
        until(lambda:register_status() == 3, 'Lower did not detect failed upstream registration', 45)
        assert 'Cascade heartbeat acknowledgement repeatedly missing' in log_path.read_text()
        emit('cascade_peer_outage_detected', elapsedSeconds=round(time.monotonic()-then, 2))
    finally:
        os.kill(upper_pid, signal.SIGCONT)
    then = time.monotonic()
    until(lambda:register_status() == 1 and log_path.read_text().count('级联注册成功:') > baseline,
          'Lower did not automatically re-register to the resumed upper platform', 40)
    upper.api('/api/v1/device-cmd/query-catalog','POST',dict(deviceId=CHILD))
    original = db('upper', 'SELECT channel_id FROM tb_device_channel WHERE device_id=? AND channel_id=?', CHILD, ALIAS)
    assert original == [(ALIAS,)], original
    emit('cascade_re_registered', elapsedSeconds=round(time.monotonic()-then, 2), originalMapping=ALIAS)

def verify_live(upper):
    params=dict(deviceId=CHILD,channelId=ALIAS)
    data=upper.api('/api/v1/live/start','POST',params)
    stream=data['streamId']
    emit('upper_live_started',stream=stream,state=data.get('state') or data.get('status'))
    try:
        until(lambda:media(19082,'rtp',stream),'Upper ZLM has no received stream')
        assert media(18082,'onvif-preview'), 'Lower ZLM has no ONVIF source'
        address=f'rtsp://127.0.0.1:19554/rtp/{stream}'
        probe=subprocess.run(['ffprobe','-rtsp_transport','tcp','-v','error','-select_streams','v:0','-show_entries','stream=codec_name,width,height','-of','csv=p=0',address],capture_output=True,text=True,timeout=15,check=True)
        assert probe.stdout.strip()=='h264,320,180',probe.stdout
        out=subprocess.run(['ffmpeg','-rtsp_transport','tcp','-v','error','-i',address,'-frames:v','10','-f','framemd5','-'],capture_output=True,text=True,timeout=15,check=True)
        frames=sum(1 for line in out.stdout.splitlines() if line and not line.startswith('#'))
        assert frames==10,frames
        emit('upper_zlm_actually_decoded',frames=frames,geometry='320x180',codec='h264')
    finally:
        upper.api('/api/v1/live/stop','POST',dict(streamId=stream))
    wait_media(19082, 'rtp', stream, False, 'Upper has not released received media', 75)
    wait_media(18082, 'onvif-preview', None, False, 'Lower has not released ONVIF proxy', 75)
    emit('two_voglander_release',upper=True,lower=True)

if __name__=='__main__': main()
