import json,sqlite3,tempfile,sys,subprocess as sp
from pathlib import Path
name=sys.argv[1]
assert name.startswith('v4med-')
def docker(*cmd):return sp.check_output(['docker',*cmd])
assert docker('inspect','--format','{{.HostConfig.NetworkMode}}',name+'-redis').strip()==b'none'
with tempfile.TemporaryDirectory() as d:
 docker("pause",name)
 try:
  for f in ('app.db','app.db-wal'):docker('cp',name+':/runtime/'+f,d+'/'+f)
 finally:docker('unpause',name)
 db=sqlite3.connect(d+'/app.db')
 db.row_factory=sqlite3.Row
 integrity=db.execute('PRAGMA integrity_check').fetchone()[0]
 residual={t:db.execute("SELECT COUNT(*) FROM tb_"+t).fetchone()[0] for t in ('stream_proxy','push_proxy','device','media_node','regional_media_lease')}
 audit=[row[0] for row in db.execute('SELECT revision FROM tb_regional_media_audit ORDER BY revision')]
 policy=db.execute('SELECT revision,body FROM tb_regional_media_policy WHERE id=1').fetchone()
 payload=json.loads(policy[1]); db.close()
items=list(map(json.loads,Path('peer.log').read_text().splitlines()))
acts=[i for i in items if i['op'] in ('pauseStream','seekStream','setStreamSpeed')]
expected=[dict(op='pauseStream',pause=True),dict(op='pauseStream',pause=False),dict(op='seekStream',position=45),dict(op='setStreamSpeed',speed=2)]
for entry in expected:entry.update(app='live',stream='qa',vhost='__defaultVhost__')
def op(k):return [i for i in items if i['op']==k]
ck={
 'zeroResidual':all(v==0 for v in residual.values()),'integrity':integrity=='ok',
 'tagRestore':payload['regionTags']=={'beijing':{'active':True,'name':'北京'},'shanghai':{'active':True,'name':'上海'}},
 'policyRestore':not any(payload[k] for k in ['nodes','deviceRegions','fallbacks','dispatchEnabled']) and policy[0]==4,
 'noFailedWrite':audit==[1,2,3,4],'addressesAndControls':acts==expected,
 'addPull':op('addStreamProxy')==[dict(op='addStreamProxy',app='live',stream='qa',vhost='__defaultVhost__')],
 'addPush':op('addStreamPusherProxy')==[dict(op='addStreamPusherProxy',app='live',stream='out',vhost='__defaultVhost__',schema='rtsp')],
 'stopPush':len(op('delStreamPusherProxy'))==1 and op('delStreamPusherProxy')[0].get('key')=='push-synthetic',
 'preview':all(op(k)==[dict(op=k,ok=True)]for k in ['flv','whep']),
 'matched':not op('unmatched')
}
Path('audit.json').write_text(json.dumps(dict(checks=ck,remaining=residual,successfulRevisions=audit),ensure_ascii=False,indent=2)+'\n')
print('Failed supplemental:',[k for k,v in ck.items()if not v])
assert all(ck.values())
