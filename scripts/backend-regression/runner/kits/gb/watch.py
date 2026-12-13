"""Listen to genuine, allowlisted Lab event notifications. Only counters leave the network namespace."""
import collections,json,time,os,sys,pathlib,urllib.request as u,urllib.parse
base='http://127.0.0.1:19091'
request=u.Request(base+'/auth/login',data=json.dumps(dict(username='admin',password=os.environ['QA_PASSWORD'])).encode(),headers={'Content-type':'application/json'})
with u.urlopen(request, timeout=10) as q:
 tok=json.load(q)['data']['accessToken']
expected={'clientcmd.query.recordinfo':3,'clientcmd.query.configdownload':1,'clientcmd.query.alarm':1}
seen=collections.Counter()
serials=set()
def persist():
 v=dict(counts=dict(seen),serials=len(serials))
 pathlib.Path('/tmp/events.tmp').write_text(json.dumps(v))
 os.replace('/tmp/events.tmp','/tmp/events.json')
try:
 persist()
 with u.urlopen(base+'/api/v1/stream/events?topics=clientcmd.query&token='+urllib.parse.quote(tok,safe=''),timeout=70) as r:
  assert r.status==200 and r.headers.get_content_type()=='text/event-stream'
  topic=''
  for raw in r:
   if raw.startswith(b'event:'):topic=raw.split(b':',1)[1].decode().strip()
   if raw.startswith(b'data:') and topic in expected:
    d=json.loads(raw.split(b':',1)[1])
    assert str(d['sn']).isdigit() and d['ts']>0
    serials.add(str(d['sn']))
    seen[topic]+=1
    persist()
    if all(seen[t]>=c for t,c in expected.items()):break
finally:
 with u.urlopen(u.Request(base+'/auth/logout',method='POST',headers={'Authorization':'Bearer '+tok}),timeout=8) as r:
  assert json.load(r)['code']==0
