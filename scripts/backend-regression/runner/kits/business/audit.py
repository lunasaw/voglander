"""Offline, sanitized, non-mutating verification of the scenario's durable facts."""
from pathlib import Path
import hashlib,json,os,re,sqlite3,subprocess,sys,tempfile
name,out=sys.argv[1:]
assert re.fullmatch('v4biz-[a-z0-9-]+',name)
def docker(*args):
    return subprocess.check_output(['docker',*args],stderr=subprocess.STDOUT)
def field(name,key):
    return docker('inspect','-f','{{.'+key+'}}',name).decode().strip()
assert field(name+'-redis','HostConfig.NetworkMode')=='none'
assert field(name,'HostConfig.NetworkMode')=='container:'+field(name+'-redis','Id')
jar=Path(os.environ['VGL_JAR'])
def digest(p):
    sha=hashlib.sha256()
    with Path(p).open('rb') as f:
        for data in iter(lambda:f.read(2**20),b''):sha.update(data)
    return sha.hexdigest()
facts={'artifact':digest(jar),'contract':digest('scenarios.json'),'syntheticJpeg':digest('vgl-synthetic.jpg'),'isolated':True}
with tempfile.TemporaryDirectory() as temp:
    docker('pause',name)
    try:
        for f in ('app.db','app.db-wal'):docker('cp',name+':/runtime/'+f,temp+'/'+f)
    finally:
        docker('unpause',name)
    conn=sqlite3.connect(temp+'/app.db')
    def key(sql):return conn.execute(sql).fetchone()[0]
    def rows(sql):return [list(x) for x in conn.execute(sql).fetchall()]
    facts['integrity']=key('PRAGMA integrity_check')
    facts['assetStates']=rows('SELECT asset_name,status,version,failure_code FROM tb_image_asset ORDER BY asset_name')
    facts['tasks']=rows('SELECT task_name,task_mode,state,planned_count,cancelled_count,failed_count,version,schedule_version FROM tb_biz_task ORDER BY task_name,task_id')
    facts['originalPayloadPresent']=key("SELECT COUNT(*) FROM tb_biz_task WHERE task_id='vgl-failed-task' AND state='FAILED' AND length(payload)>0 AND last_execution_id='vgl-failed-execution'")==1
    facts['originalExecutionFailed']=key("SELECT COUNT(*) FROM tb_biz_task_execution WHERE task_id='vgl-failed-task' AND state='FAILED' AND execution_id='vgl-failed-execution' AND attempt_count=3 AND max_attempts=3")==1
    facts['scheduledCancelled']=key("SELECT COUNT(*) FROM tb_biz_task WHERE task_name='VGL-Scheduled' AND state='CANCELLED' AND version=5 AND schedule_version=2 AND cancelled_count=4 AND planned_count=4")==1
    facts['retryTasks']=key("SELECT COUNT(*) FROM tb_biz_task WHERE origin_task_id='vgl-failed-task' AND origin_execution_id='vgl-failed-execution' AND task_mode='ONCE'")
    facts['retriesWithConfiguration']=key("SELECT COUNT(*) FROM tb_biz_task t JOIN tb_image_collection_config c ON c.task_id=t.task_id JOIN tb_image_collection_config prev ON prev.task_id=t.origin_task_id WHERE t.origin_task_id='vgl-failed-task' AND t.origin_execution_id='vgl-failed-execution' AND c.channel_id=prev.channel_id AND c.device_id=prev.device_id AND c.retention_policy=prev.retention_policy")
    facts['plugins']=rows("SELECT plugin_version,lifecycle_state,revision FROM tb_vision_plugin_version WHERE site_key='vgl-qa' AND plugin_id='vgl.synthetic' ORDER BY plugin_version")
    conn.close()
logs=docker('logs',name).decode(errors='replace')
facts['receipts']=re.findall(r'^V4_RECEIPT (1\.2\.[34] (?:VERIFIED|BUILT|SELF_TESTED) [123])$',logs,re.M)
facts['injectedDeletionFaults']=logs.count('V4_STORAGE_FAULT delete')
facts['remainingFiles']=int(docker('exec',name,'sh','-c','find /runtime/objects -type f | wc -l'))
checks={
'dbIntegrity':facts['integrity']=='ok',
'originalFailurePreserved':facts['originalPayloadPresent'] and facts['originalExecutionFailed'],
'scheduledCancelled':facts['scheduledCancelled'],
'singleRetry':facts['retryTasks']==facts['retriesWithConfiguration']==1,
'deletionFaultExercised':facts['injectedDeletionFaults']==1,
'assetCleanup':facts['remainingFiles']==0 and [r[:2] for r in facts['assetStates']]==[['VGL-Image','DELETED'],['VGL-Prior-Failure','DELETED']],
'trustedWorker':facts['receipts']==[f'1.2.{v} {s} {i}' for v in (3,4) for i,s in enumerate(['VERIFIED','BUILT','SELF_TESTED'],1)],
'revokedVersions':facts['plugins']==[['1.2.3','REVOKED',6],['1.2.4','REVOKED',6]]}
facts['checks']=checks
Path(out,'db-check.json').write_text(json.dumps(facts,ensure_ascii=False,indent=2)+'\n')
print('storage checks needing investigation',[k for k,v in checks.items()if not v])
sys.exit(int(not all(checks.values())))
