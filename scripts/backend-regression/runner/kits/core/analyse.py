import os
import json,hashlib,collections,sys
from pathlib import Path
data=json.load(open('scenarios.json'))
steps=[(group,i+1,step) for group,items in data['groups'].items() for i,step in enumerate(items)]
def digest(file):return hashlib.sha256(Path(file).read_bytes()).hexdigest()
def check(file):
 r=json.load(open(file))
 assert r['scenarioSHA256']==digest('scenarios.json') and r['collectionSHA256']==digest('collection.json')
 assert len(steps)==r['requests']==len(r['executions'])
 failed={i['step'] for i in r['failures']}
 assert None not in failed
 errors=[]
 for i in sorted(failed):
  group,n,s=steps[i-1];x=r['executions'][i-1]
  errors.append(dict(step=i,group=group,within=n,method=s['method'],path=s['path'],expectedHTTP=s['status'],expectedCode=s.get('code'),actualHTTP=x['status'],**({'actualCode':x['code']} if x.get('code') is not None else {}),failedAssertions=x['failed']))
 print(file,len(steps),r['assertions'],len(failed),len(r['failures']),collections.Counter(x['group']for x in errors))
 return errors
errs=check(sys.argv[1])
if len(sys.argv)>2:
 other=check(sys.argv[2]);print('same failures',errs==other)
 if errs!=other:print('delta',[(x['step'],x['group']) for x in errs+other if x not in errs or x not in other][:20])
Path('failed.json').write_text(json.dumps({'sha':os.environ['TESTED_COMMIT'],'contractBaseline':data['sha'],'contract':digest('scenarios.json'),'failures':errs},ensure_ascii=False,indent=2))
