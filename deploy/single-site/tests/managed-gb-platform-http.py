"""Run only against a disposable managed synthetic GB sidecar or its edge."""
import json, os, subprocess, time
from urllib.request import Request, urlopen
from urllib.error import HTTPError

base=os.environ['GB_LAB_BASE_URL'].rstrip('/')+'/'
prefix=os.environ.get('GB_LAB_API_PREFIX','')
sub=prefix+'api/v1/lab/client/'
token=None
def request(path,body=None,expected=200,parse=True,method=None):
    headers={'Accept':'application/json' if parse else 'video/x-flv'}
    if token: headers['Authorization']='Bearer '+token
    if body is not None: headers['Content-Type']='application/json'
    try:
        response=urlopen(Request(base+path,None if body is None else json.dumps(body).encode(),headers,method=method),timeout=20)
    except HTTPError as err:
        assert err.code==expected,(path,err.code,expected)
        return None
    with response:
        assert response.status==expected,(path,response.status,expected)
        if not parse: return response.read(180000)
        item=json.load(response)
        assert item['code']==0,(path,item.get('code'))
        return item.get('data')
def action(name): return request(sub+'platform/command',{'action':name},202)
def topics(): return {item['topic'] for item in request(sub+'platform/timeline')['items']}
def await_topics(wanted):
    deadline=time.monotonic()+7
    while time.monotonic()<deadline:
        observed=topics()
        if wanted.issubset(observed): return observed
        time.sleep(.2)
    assert False,sorted(wanted-observed)

request(sub+'platform/timeline',expected=403)
token=request(prefix+'auth/login',{'username':'admin','password':os.environ['VOG_ADMIN_PASSWORD']})['accessToken']
request(sub+'register',{'expires':300})
await_topics({'device.register','clientcmd.register.ok'})
request(sub+'catalog/push',{'channelCount':1})
request(sub+'keepalive',{})
await_topics({'device.catalog','device.keepalive'})
for name in ('CATALOG','INFO','STATUS','PTZ_LEFT','PTZ_STOP'):
    action(name); time.sleep(.3)
await_topics({'clientcmd.query.catalog','clientcmd.query.deviceinfo','clientcmd.query.devicestatus','clientcmd.ptz','device.info','device.status'})
request(sub+'platform/command',{'action':'CATALOG','deviceId':'99999999999999999999'},400)
request(sub+'platform/command',{'action':'BROADCAST'},400)
action('PLAY')
video=request(sub+'platform/media.flv',parse=False)
assert video.startswith(b'FLV')
decoded=subprocess.run(['ffmpeg','-v','error','-f','flv','-i','pipe:0','-frames:v','3','-f','framehash','pipe:1'],
    input=video,capture_output=True,check=True).stdout
assert len([line for line in decoded.splitlines() if line and not line.startswith(b'#')])==3
action('STOP')
request(sub+'platform/media.flv',expected=404,parse=False)
assert request(sub+'push/status')['state']=='IDLE'
extras=('RECORD_START','RECORD_STOP','RECORD_QUERY','PRESET_SET_1','PRESET_QUERY','PRESET_CALL_1','PRESET_DELETE_1',
        'GUARD_ARM','GUARD_DISARM','CONFIG_BASIC_QUERY','POSITION_QUERY','REBOOT')
for name in extras:
    action(name); time.sleep(.2)
required={'clientcmd.record','clientcmd.query.recordinfo','clientcmd.preset','clientcmd.query.preset',
          'clientcmd.guard','clientcmd.query.configdownload','clientcmd.query.mobileposition','clientcmd.reboot'}
observed=await_topics(required|{'clientcmd.bye'})
action('PLAY')
time.sleep(.8)
assert request(sub+'push/status')['state']=='RUNNING'
switch=prefix+'business-settings/protocol-lab'
request(switch,{'enabled':False},method='PUT')
request(sub+'platform/timeline',expected=403)
request(sub+'platform/command',{'action':'CATALOG'},403)
request(sub+'platform/media.flv',expected=403,parse=False)
request(switch,{'enabled':True},method='PUT')
assert request(sub+'push/status')['state']=='IDLE'
request(sub+'platform/media.flv',expected=404,parse=False)
request(sub+'unregister',{})
print(json.dumps({'actual_sip_topics':sorted(observed),'flv_decoded_frames':3,'disabled_released_media':True}))
