"""Listen to genuine, allowlisted Lab event notifications. Only counters leave the network namespace."""
import collections,json,os,pathlib,socket,struct,urllib.request as u,urllib.parse
base='http://127.0.0.1:19091'
request=u.Request(base+'/auth/login',data=json.dumps(dict(username='admin',password=os.environ['QA_PASSWORD'])).encode(),headers={'Content-type':'application/json'})
with u.urlopen(request, timeout=10) as q:
 tok=json.load(q)['data']['accessToken']
expected={'clientcmd.query.recordinfo':3,'clientcmd.query.configdownload':1,'clientcmd.query.alarm':1}
seen=collections.Counter()
serials=set()
invites=set()
def send_rtp(event):
 # The Lab publishes the negotiated destination only after handling INVITE.
 # Keep the synthetic PS packet inside the isolated fixture.
 target=(event['mediaIp'], event['mediaPort'])
 call=event['callId']
 if target!=('127.0.0.1',21001) or not call or call in invites:
  return
 header=struct.pack('!BBHII',0x80,0x80|96,1,9000,int(event['ssrc']))
 packet=header+bytes.fromhex('000001ba440004000401000003f8000001b9')
 with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as source:
  source.sendto(packet, target)
 invites.add(call)
def persist():
 v=dict(counts=dict(seen),serials=len(serials))
 pathlib.Path('/tmp/events.tmp').write_text(json.dumps(v))
 os.replace('/tmp/events.tmp','/tmp/events.json')
try:
 persist()
 with u.urlopen(base+'/api/v1/stream/events?topics=clientcmd.query,clientcmd.invite&token='+urllib.parse.quote(tok,safe=''),timeout=70) as r:
  assert r.status==200 and r.headers.get_content_type()=='text/event-stream'
  topic=''
  for raw in r:
   if raw.startswith(b'event:'):topic=raw.split(b':',1)[1].decode().strip()
   if raw.startswith(b'data:') and topic=='clientcmd.invite':
    send_rtp(json.loads(raw.split(b':',1)[1]))
   if raw.startswith(b'data:') and topic in expected:
    d=json.loads(raw.split(b':',1)[1])
    assert str(d['sn']).isdigit() and d['ts']>0
    serials.add(str(d['sn']))
    seen[topic]+=1
    persist()
   if len(invites)==3 and all(seen[t]>=c for t,c in expected.items()):break
finally:
 with u.urlopen(u.Request(base+'/auth/logout',method='POST',headers={'Authorization':'Bearer '+tok}),timeout=8) as r:
  assert json.load(r)['code']==0
