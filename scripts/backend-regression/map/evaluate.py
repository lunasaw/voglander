import os
from pathlib import Path
import hashlib,json,collections
load=lambda p:json.loads(Path(p).read_text())
hashfile=lambda p:hashlib.sha256(Path(p).read_bytes()).hexdigest()
r=load('result.json');g=load('scenarios.json')['groups']
assert hashfile('scenarios.json')==r['scenarioSHA256']
assert hashfile('collection.json')==r['collectionSHA256']
flat=[(n,i,s) for n,b in g.items() for i,s in enumerate(b,1)]
assert len(flat)==r['requests']==len(r['executions'])
audit=[json.loads(line) for line in Path('provider.ndjson').read_text().splitlines() if line!='ready']
assert all(a['verified'] and a['tls'] in ['TLSv1.2','TLSv1.3'] for a in audit), 'provider assertion failure'
x=['/v3/log/init','/v3/direction/walking','/v3/assistant/coordinate/convert','/v4/map/styles']
expected=[(1,p,'ok') for p in x]+[(1,x[1],'ok'),(1,x[2],'ok')]+[(2,p,'ok') for p in x]+[(2,x[1],'unavailable'),(2,x[2],'html'),(2,x[3],'binary'),(2,x[0],'redirect'),(2,x[1],'ok')]
observed=[(a['epoch'],a['path'],a['kind']) for a in audit]
failures=[];totals=collections.defaultdict(lambda:{'steps':0,'assertions':0,'failedSteps':0}); endpoints=collections.defaultdict(lambda:{'steps':0,'assertions':0,'failedSteps':0})
for (n,i,s),e in zip(flat,r['executions']):
 bad=bool(e['failed']) or not e['assertions'] or e['status']!=s['status'] or ('code' in s and e['code']!=s['code'])
 for count in (totals[n],endpoints[s['method']+' '+s['route']]):
  count['steps']+=1;count['assertions']+=e['assertions'];count['failedSteps']+=int(bad)
 if bad:failures.append(dict(group=n,index=i,step=e['step'],method=s['method'],path=s['route'],label=s['label'],expected=[s['status'],s.get('code')],actual=[e['status'],e['code']],assertionIndex=e['failed']))
summary=dict(source=os.environ['TESTED_COMMIT'],logCheck=r['logCheck'],contractBaseline=load('scenarios.json')['commit'],artifact=Path('artifact.sha256').read_text().strip(),scenarioSHA256=r['scenarioSHA256'],collectionSHA256=r['collectionSHA256'],openapiSHA256=hashfile('openapi.json'),exportedMethods=load('openapi-origin.json')['targetMethods'],groups=totals,routes=endpoints,requests=len(flat),assertions=r['assertions'],providerCalls=len(audit),providerLedgerExact=expected==observed,failedSteps=failures,failedAssertions=len(r['failures']),fixture=load('fixture.json'),cleanup=load('cleanup.json'),after=load('after.json'))
Path('summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({k:summary[k] for k in ['requests','assertions','providerCalls','providerLedgerExact','failedAssertions']},ensure_ascii=False))
for f in failures:print(f)
assert r['logCheck']['passed'], 'log verification'
assert expected==observed and not failures and not r['failures'] and not r['exitCode']
