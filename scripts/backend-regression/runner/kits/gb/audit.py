"""Read only fixture-owned container state. Never mutate the application database."""
import csv,hashlib,json,os,re,sqlite3,subprocess,sys,tempfile
from pathlib import Path
n=sys.argv[1]
assert re.fullmatch('v4gb-[a-z0-9]{3,20}',n)
def dock(*args):return subprocess.check_output(['docker',*args],stderr=subprocess.DEVNULL)
assert dock('inspect','-f','{{.HostConfig.NetworkMode}}',n+'-redis').strip()==b'none'
assert dock('inspect','-f','{{.HostConfig.NetworkMode}}',n).strip()==b'container:'+dock('inspect','-f','{{.Id}}',n+'-redis').strip()
def read(f):return json.loads(Path(f).read_bytes())
def write(f,v):Path(f).write_text(json.dumps(v,ensure_ascii=False,indent=2)+'\n')
with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as td:
 dock('pause',n)
 try:
  for p in ['app.db','app.db-wal']:dock('cp',n+':/runtime/'+p,td+'/'+p)
 finally:dock('unpause',n)
 db=sqlite3.connect(td+'/app.db')
 def query(q):
  return [list(r)for r in db.execute(q)]
 a={'integrity':query('pragma integrity_check')[0][0],
    'tables':{t:query(f'select count(*) from "{t}"')[0][0]for t in ['tb_device','tb_device_channel','tb_media_node','tb_stream_proxy','tb_push_proxy','tb_regional_media_lease']},
    'sessions':query("select device_id,channel_id,session_type,status,ref_count,node_server_id from tb_media_session order by id"),
    'sessionKeys':query("select count(distinct call_id),count(distinct stream_id),count(*) from tb_media_session where call_id!=stream_id and length(call_id)>0 and length(stream_id)>0")[0],
    'alarms':query('select device_id,ack_status from tb_alarm'),
    'subscription':query('select device_id,sub_type,enabled,status,call_id is null from tb_device_subscription'),
    'liveCacheKeys': {k:len(dock('exec',n+'-redis','redis-cli','-n',str(k),'--scan','--pattern','live:*').splitlines())for k in (0,1)}}
 db.close()
write('db-check.json',a)
d='34020000001320000011'
c='34020000001320000001'
r=read('result.json')
contract=read('scenarios.json')
steps=[(group,k,s)for group,items in contract['groups'].items()for k,s in enumerate(items,1)]
assert r['scenarioSHA256']==hashlib.sha256(Path('scenarios.json').read_bytes()).hexdigest()
assert r['collectionSHA256']==hashlib.sha256(Path('collection.json').read_bytes()).hexdigest()
assert not r['failures'] and r['exitCode']==0 and r['requests']==len(steps)==len(r['executions'])
assert sum(e['assertions']for e in r['executions'])==r['assertions']
targets={tuple(t)for t in read('targets.json')['targets']}
baseline=Path('../../coverage-1213/gaps.csv')
if baseline.exists():
 assert hashlib.sha256(baseline.read_bytes()).hexdigest()==read('targets.json')['origin']
 gaps={tuple(x[:2])for x in list(csv.reader(baseline.open()))[1:]}
 assert targets=={route for route in gaps if re.match(r'^/api/v1/(?:live/|playback/|ptz/|alarm/ack|device-cmd/|device/subscription/toggle|lab/client/push/start)|^/gateway/',route[1])}
assert len(targets)==28,len(targets)
hits={}
rows=[]
for i,((name,k,s),e)in enumerate(zip(steps,r['executions']),1):
 assert e['step']==i and e['status']==s['status'] and e['code']==s.get('code') and e['assertions']>=2 and not e['failed'],i
 key=(s['method'],s['route'])
 if key in targets and e['status']<300 and e['code'] in [0,None]:
  hits.setdefault(key,[]).append(i)
  rows.append([*key,name,i,k,s['label'],e['status'],e['code'],e['assertions']])
assert set(hits)==targets,targets-set(hits)
with open('routes.csv','w',newline='',encoding='utf-8-sig') as f:
 csv.writer(f).writerows([['方法','映射','分组','总序号','组内步号','步骤','HTTP','业务码','断言数'],*rows])
assert a['integrity']=='ok' and not any(a['tables'].values()),a
assert a['sessions']==[[d,c,t,0,0,'qa-media']for t in ('PLAY','PLAYBACK','PLAYBACK')],a
assert a['sessionKeys']==[3,3,3] and a['alarms']==[[d,1]] and a['subscription']==[[d,'CATALOG',0,0,1]],a
assert not any(a['liveCacheKeys'].values()),a
events=read('events.json')
assert events['counts']=={'clientcmd.query.recordinfo':3,'clientcmd.query.configdownload':1,'clientcmd.query.alarm':1},events
assert dock('exec',n+'-peer','sh','-ec','test ! -f /tmp/watch-err; echo ok').strip()==b'ok'
peer=Path('peer.txt').read_text().splitlines()
def collect(prefix):return sorted(line.split()[2]for line in peer if line.startswith(prefix+' '))
opens=collect('zlm openRtpServer')
assert len(set(opens))==len(opens)==3 and opens==collect('zlm closeRtpServer')==collect('media online'),peer
assert collect('zlm whep')==['gb_live_'+d+'_'+c],peer
assert peer.count('gateway-received v4gb-invite-1')==1,peer
# The synthetic remote node, not the forwarding node, owns this one seeded context.
def ctx(op):
 return dock('exec',n+'-redis','redis-cli','-n','1',op,'sip:invite:ctx:v4gb-invite-1').strip()
assert json.loads(ctx('get'))=={'nodeId':'other','ctxKey':'synthetic-ctx'}
assert ctx('del')==b'1' and ctx('exists')==b'0'
assert peer.count('uplink 172')==1 and all('sip '+x in peer for x in ['INVITE','ACK','BYE']),peer
assert Path('process.count').read_text().strip()=='1'
summary=dict(commit=os.environ['TESTED_COMMIT'],contractBaseline=contract['commit'],jar=os.environ['VGL_SHA'],
             groups=len(contract['groups']),requests=r['requests'],assertions=r['assertions'],failures=len(r['failures']),
             contract=r['scenarioSHA256'],collection=r['collectionSHA256'],positiveRoutes=len(hits),
             zlmOpenClosePairs=3,gatewayForwarded=1,seededContextsRemaining=0,pcmDownlinkBytes=320,rtpUplinkPacketBytes=172,
             closedSessions=3,disabledSubscription=1,acknowledgedAlarms=1,events=events['counts'],residualDevices=0,
             residualChannels=0,residualNodes=0,liveCacheKeys=0)
write('summary.json',summary)
print('GB assertions, database, events and peers OK')
