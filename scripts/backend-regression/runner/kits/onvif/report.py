"""Build a reproducible, response-free report from a previously saved run."""
from pathlib import Path
import csv,hashlib,json,sys
root=Path(__file__).resolve().parent
run=Path(sys.argv[1]).resolve()
load=lambda name:json.loads((run/(name+'.json')).read_bytes())
readhash=lambda name:hashlib.sha256((run/(name+'.json')).read_bytes()).hexdigest()
s=load('scenarios')
result=load('result')
assert result['scenarioSHA256']==readhash('scenarios') and result['collectionSHA256']==readhash('collection')
base=root/'../../coverage-1213'
gaps={(m,p) for m,p,*_ in csv.reader((base/'gaps.csv').open()) if '/onvif/' in p}
expected={(m,p) for m,p,*_ in list(csv.reader((base/'routes.csv').open()))[1:]}
assert len(gaps)==59 and len(expected)==430
before,after,peer=map(load,['before','after','peer'])
recordings='GET /api/v1/cloud-recordings/file/{key}'
rows=[(n,j,step) for n,ss in s['groups'].items() for j,step in enumerate(ss,1)]
records=result['executions']
assert len(rows)==len(records)==result['requests']
summaries={}
passed=set()
allkeys=set()
failed=[]
with (run/'coverage.csv').open('w',encoding='utf-8-sig',newline='') as f:
    w=csv.writer(f)
    w.writerow(['序号','场景','组内步骤','检查项','方法','映射','HTTP','业务码','断言数','断言通过','正常响应','原 59 条','按需启用'])
    for i,((n,j,step),r) in enumerate(zip(rows,records),1):
        assert r['step']==i and step['script']
        key=(step['method'],step['route'])
        allkeys.add(key)
        if key not in expected:assert ' '.join(key)==recordings
        ok=not r['failed'] and r['assertions']>=2 and r['status']==step['status'] and r['code']==step.get('code')
        positive=ok and r['status']==200 and r['code'] in (0,None)
        if positive:passed.add(key)
        if not ok:failed.append(i)
        summary=summaries.setdefault(n,dict(requests=0,tests=0,failures=[]))
        summary['requests']+=1
        summary['tests']+=r['assertions']
        if not ok:summary['failures'].append(i)
        w.writerow([i,n,j,step['label'],*key,r['status'],r['code'],r['assertions'],ok,positive,key in gaps,key not in expected])
assert sum(i['tests'] for i in summaries.values())==result['assertions']
repro=len(summaries)==1
scope=gaps if not repro else gaps.intersection({(step['method'],step['route']) for _,_,step in rows if step['status']==200})
metrics=peer['metrics']
readiness=result.get('cameraReadiness',[])
ready=(not readiness) if repro else (len(readiness)==1 and readiness[0].get('step')==103 and readiness[0].get('ready') is True and readiness[0].get('mp4Header') is True and readiness[0].get('bytes',0)>=8)
(run/'readiness.json').write_text(json.dumps(dict(required=not repro,passed=ready,observations=readiness),indent=2)+'\n')
conditions={
    'cameraFileReady':ready,
    'http':not result['exitCode'] and not result['failures'] and not failed,
    'normalResponses':scope<=passed,
    'closedMediaProxies':not peer['open'] and metrics.get('addStreamProxy',0)==metrics.get('removed',0)==(0 if repro else 6),
    'externalDependencies':not peer['errs'] and metrics.get('searchOnvifDevice')==(1 if repro else 3) and (repro or (
        metrics.get('worker')==metrics.get('getSnap')==1 and metrics.get('startRecord')==metrics.get('stopRecord')==2
        and metrics.get('liveArchive')==metrics.get('offlineAfterPlayback')==metrics.get('offlineAfterRejection')==1 and metrics.get('close_streams')==2
        and any(' '.join(k)==recordings for k in passed))),
    'sqliteIntegrity':before['integrity']==after['integrity']=='ok',
    'databaseRestored':before['tables']==after['tables'] and before['orphanTrust']==after['orphanTrust']==0,
}
report=dict(scenarioSHA256=readhash('scenarios'),candidateSHA256=(run/'candidate.sha256').read_text().split()[0],
    originalGaps=59,source='repro' if repro else 'onvif',gapRoutesUnderTest=len(scope),positiveGapRoutes=len(scope&passed),
    missing=[' '.join(k) for k in sorted(scope-passed)],extra=[' '.join(k) for k in sorted(passed-expected)],
    requests=result['requests'],assertions=result['assertions'],failureSteps=failed,groups=summaries,
    conditions=conditions,orphanTrust=after['orphanTrust'],unexpectedTables=after['unexpected'],passed=all(conditions.values()))
(run/'summary.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
print('positive routes',report['positiveGapRoutes'],'of',report['gapRoutesUnderTest'],'failed checks',[k for k,v in conditions.items() if not v])
sys.exit(0 if report['passed'] else 1)
