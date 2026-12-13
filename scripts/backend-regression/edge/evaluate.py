import os
"""Cross-check fixed collection semantics and real HTTP responses without retaining auth headers."""
from pathlib import Path
from collections import defaultdict
import json,hashlib,sys

def get(path):
    return json.loads(Path(path).read_text())
def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()
def bucket():
    return {'steps':0,'assertions':0,'failedSteps':0}
r=get('result.json')
doc=get('scenarios.json')
specs=[(name,j,s) for name,rows in doc['groups'].items() for j,s in enumerate(rows,1)]
groups=defaultdict(bucket)
routes=defaultdict(bucket)
failed=[]
for idx,(name,j,s) in enumerate(specs,1):
    e=r['executions'][idx-1] if idx<=len(r['executions']) else {}
    target=2+int('code' in s)+int('msg' in s)
    bad=(e.get('step')!=idx or e.get('status')!=s['status'] or e.get('code')!=s.get('code')
        or e.get('failed') or e.get('assertions')!=target or e.get('requestError')
        or any(value is False for key,value in e.items() if key!='requestError'))
    for counter in (groups[name],routes[s['method']+' '+s['route']]):
        counter['steps']+=1
        counter['assertions']+=e.get('assertions',0)
        counter['failedSteps']+=int(bool(bad))
    if bad:
        failed.append(dict(group=name,index=j,step=idx,method=s['method'],path=s['route'],label=s['label'],
            expected=[s['status'],s.get('code')],actual=[e.get('status'),e.get('code')],assertionIndex=e.get('failed'),
            checks=[k for k,v in e.items() if v is False and k!='requestError']))
audit=Path('provider.txt').read_text().splitlines()
seed=get('fixture.json')
cleanup=get('cleanup.json')
after=get('after.json')
snapshots=r['mapSnapshots']
checks=dict(
    version=r['newman']=='6.2.3' and doc['version']=='edge-errors-1.0',
    inputHashes=sha('scenarios.json')==r['scenarioSHA256'] and sha('collection.json')==r['collectionSHA256'],
    expectedCounts=len(specs)==r['requests']==len(r['executions'])==25 and r['assertions']==78,
    newmanPassed=not failed and not r['failures'],logRedaction=r['logCheck']['passed'],
    mapUnchanged=snapshots==[{'step':step,'sha256':cleanup['configSHA256']} for step in range(3,9)],
    providerLedgerExact=audit==['ready'],assetDataUnchanged=seed['snapshot']==cleanup['snapshotBeforeRemoval'],
    cleanup=cleanup['assetsRemoved']==5 and cleanup['remainingAssets']==cleanup['remainingObjects']==0
        and cleanup['userIdsAndRolesUnchanged'] and cleanup['mapFileRemoved'] and cleanup['integrity']=='ok',
    after=after['thumbnailAssetsNotFound']==5 and after['settingsEmpty'] and after['proxyUnavailable'] and after['integrity']=='ok')
summary=dict(source=os.environ['TESTED_COMMIT'],artifact=Path('artifact.sha256').read_text().strip(),
    scenarioSHA256=r['scenarioSHA256'],collectionSHA256=r['collectionSHA256'],openapiSHA256=sha('openapi.json'),
    exportedMethods=get('openapi-origin.json')['targetMethods'],groups=groups,routes=routes,
    requests=r['requests'],assertions=r['assertions'],failedSteps=failed,failedAssertions=len(r['failures']),
    providerCalls=audit.count('connection'),providerLedgerExact=checks['providerLedgerExact'],fixture=seed,
    cleanup=cleanup,after=after,logCheck=r['logCheck'],checks=checks)
Path('summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({k:summary[k] for k in ('requests','assertions','failedAssertions','providerCalls','checks')}))
for case in failed: print(case)
sys.exit(0 if all(checks.values()) else 1)
