from pathlib import Path
import csv,json,sys,hashlib
def load(p):return json.loads(Path(p).read_bytes())
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
steps=[s for a in load('scenarios.json')['groups'].values() for s in a]
r=load('result.json')
assert sha('scenarios.json')==r['scenarioSHA256'] and sha('collection.json')==r['collectionSHA256']
assert len(steps)==r['requests']==len(r['executions'])
assert r['assertions']==sum(e['assertions']for e in r['executions'])
clips=[line.split()for line in Path('fixture.txt').read_text().splitlines()]
assert len(clips)==2 and [int(x[2])for x in clips]==[18695,2436]
confirmed=set(); errors=[]; files=[]; rows=[]
schema=load('openapi.json')
expected={(m.upper(),p)for p,spec in schema['paths'].items()for m in spec}
assert len(expected)==4
for i,(s,e) in enumerate(zip(steps,r['executions']),1):
 assert e['step']==i
 key=(s['method'],s['route'])
 assert key in expected or s['route'].startswith('/auth/')
 passed=e['status']==s['status'] and e['code']==s.get('code') and not e['failed'] and e['assertions']>=2
 if passed and key in expected and e['status']==200 and e['code'] in (0,None):confirmed.add(key)
 if not passed:errors.append(dict(step=i,label=s['label'],method=key[0],route=key[1],expectedHTTP=s['status'],expectedCode=s.get('code'),actualHTTP=e['status'],actualCode=e['code'],failures=e['failed'],errorKind=e.get('errorKind','other')))
 if e.get('fileProof'):files.append(dict(status=e['status'],**e['fileProof']))
 rows.append([i,*key,s['label'],s['status'],e['status'],s.get('code'),e.get('code'),e['assertions'],passed])
with open('coverage.csv','w',encoding='utf-8-sig',newline='') as f:csv.writer(f).writerows([['步号','方法','映射','断言','预期HTTP','实际HTTP','预期业务码','实际业务码','测试数','通过'],*rows])
full=([{'status':200,'bytes':int(row[2]),'sha256':row[3],'hasFtyp':True}for row in clips]==[x for x in files if x['status']==200])
rangeOK=([x for x in files if x['status']==206]==[dict(status=206,bytes=16,sha256='9ed32ed8c758438dcb73636d080fa4ffe65b94b8c737e0c3aa5199a3a7fb36b5',hasFtyp=True)])
report=dict(contract=r['scenarioSHA256'],collection=r['collectionSHA256'],jar=Path('candidate.sha256').read_text().strip(),openapi=sha('openapi.json'),groups=1,requests=r['requests'],assertions=r['assertions'],failedRequests=len(errors),failedAssertions=len(r['failures']),errors=errors,verifiedOptionalRoutes=[' '.join(k)for k in sorted(confirmed)],additionalToOriginal430=True,files=files,fullBodiesMatched=full,videoRangeMatched=rangeOK,passed=bool(r['exitCode']==0 and not errors and not r['failures'] and expected==confirmed and full and rangeOK))
Path('summary.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
print('GB Cloud',r['requests'],'requests',r['assertions'],'assertions',len(confirmed),'positive routes','video hashes',full,'range',rangeOK)
for row in errors:print(row['step'],row['label'],'expected',row['expectedHTTP'],row['expectedCode'],'received',row['actualHTTP'],row['actualCode'])
if not report['passed']:sys.exit(1)
