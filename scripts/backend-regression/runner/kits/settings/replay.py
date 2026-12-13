import json,subprocess as sp,secrets,sys,os,hashlib,tempfile,sqlite3,time,shutil
from pathlib import Path
root=Path(__file__).resolve().parent
os.umask(0o077)
name='bs-verify-'+secrets.token_hex(6)
dest=Path(sys.argv[1]).absolute() if len(sys.argv)>1 else root/name
dest.mkdir(exist_ok=False)
shutil.copyfile(root/'contract.json',dest/'contract.json')
raw=(dest/'contract.json').read_bytes()
data=json.loads(raw);g=data['groups'];order=data['phaseOrder']
summary=dict(contract=hashlib.sha256(raw).hexdigest(),commit=os.environ['TESTED_COMMIT'],contractBaseline=data['commit'],phases={},checks={})
def save(): (dest/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2))
def docker(*args):return sp.check_output(['docker',*args])
def sh(s):return docker('exec',name,'sh','-ec',s)
def run(phase):
 folders={n:g[n] for n in order[phase]}
 d=dest/phase;d.mkdir()
 (d/'scenarios.json').write_text(json.dumps(dict(groups=folders),ensure_ascii=False))
 print(phase,flush=True)
 rc=sp.call(['bash',root/'exec.sh',name],cwd=d)
 a=json.loads((d/'result.json').read_bytes());summary['phases'][phase]=dict(groups=len(folders),requests=a['requests'],assertions=a['assertions'],failures=len(a['failures']),sha256=a['scenarioSHA256'])
 save()
 assert rc==a['exitCode']==0 and not a['failures'] and a['requests']==sum(map(len,folders.values()))
def start(mode):
 sp.run(['bash',root/'start.sh',name,mode],check=True)
 time.sleep(4)
def clean():
 sp.run(['docker','rm','-f',name,name+'-redis'],stdout=sp.DEVNULL,stderr=sp.DEVNULL)
 assert not docker('ps','-aq','--filter','name='+name).strip()
def audit():
 with tempfile.TemporaryDirectory() as temp:
  docker('pause',name)
  try:
   for f in ['app.db','app.db-wal']:docker('cp',name+':/runtime/'+f,temp+'/'+f)
  finally:docker('unpause',name)
  db=sqlite3.connect(temp+'/app.db')
  def query(q):return db.execute(q).fetchall()
  assert query('pragma integrity_check')==[('ok',)]
  counts={t:query('select count(*) from tb_'+t)[0][0] for t in ['user','device','device_channel','stream_proxy','push_proxy']}
  print('counts',counts)
  assert counts==dict(user=1,device=0,device_channel=0,stream_proxy=0,push_proxy=0)
  rev,contents=query('select revision,contents from tb_image_collection_region_setting where id=1')[0]
  assert rev==2 and json.loads(contents)['bindings']==[]
  assert query('select revision,allowed_subnets,discovery_enabled from tb_onvif_network_setting where id=1')==[(7,'10.77.0.0/24',0)]
  switches=query('select boolean_value,revision from tb_business_setting_kv order by boolean_value')
  assert sorted(switches)==[(0,4),(1,4)],switches
  db.close()
  web=sh('cd /runtime/home/.voglander; test ! -e amap-settings.route; cat amap-settings')
  assert b'a1'*16 not in web and b'c3'*16 not in web and len(web.splitlines()[1])>32
  summary['checks'].update(integrity='ok',counts=counts,bindings=0,ONVIF='restored',webSecuritySealed=True,routeRemoved=True,runtimeRevisions=[4,4])
  save()
cfg='cd /runtime/home/.voglander; '
files='sip-settings amap-settings amap-settings.route'
def hashes():return sh(cfg+'sha256sum '+files)
def primary():
 start('main')
 run('main')
 saved=hashes()
 assert sh(cfg+'stat -c %a sip-settings').strip()==b'600'
 assert not b'Synth-' in sh(cfg+'tail -1 sip-settings')
 identity=docker('inspect','-f','{{.Id}}',name)
 since=docker('inspect','-f','{{.State.StartedAt}}',name)
 docker('restart','-t','10',name)
 sp.run(['bash',root/'ready.sh',name],check=True)
 assert identity==docker('inspect','-f','{{.Id}}',name) and since!=docker('inspect','-f','{{.State.StartedAt}}',name)
 assert saved==hashes()
 run('restart')
 summary['checks'].update(realRestart=True,filesUnchanged=True,sipSealed=True)
 sh(cfg+'for f in '+files+'; do cp -p "$f" "$f.saved"; done; head -5 sip-settings.saved >sip-settings; echo "invalid-fixture" >>sip-settings; printf broken >amap-settings; printf broken >amap-settings.route')
 bad=hashes()
 assert bad!=saved
 try:
  run('corrupt')
  assert hashes()==bad
 finally:
  sh(cfg+'for f in '+files+'; do mv "$f.saved" "$f"; done')
 assert hashes()==saved
 run('recovered')
 summary['checks'].update(failedWritesPreservedBytes=True,recovered=True)
 run('cleanup')
 time.sleep(3)
 summary['checks']['lab']=json.loads(sp.check_output(['bash',root/'lab.sh',name]))
 save()
 audit()
try:
 primary()
 clean()
 start('negative')
 run('negative')
 clean()
 start('main')
 sh('mkdir -p /runtime/home/.voglander; '+cfg+'printf false >protocol-lab-enabled')
 run('legacy')
 assert sh(cfg+'cat protocol-lab-enabled')==b'false'
 summary['checks'].update(legacyFileUnchanged=True)
finally:
 clean()
 summary['checks']['removedIsolatedInstances']=True
 save()
assert set(summary['phases'])==set(order)
total={k:sum(v[k] for v in summary['phases'].values()) for k in ['groups','requests','assertions','failures']}
assert total['groups']==len(g) and total['requests']==sum(map(len,g.values())) and not total['failures']
summary['totals']=total
save()
print(total)
