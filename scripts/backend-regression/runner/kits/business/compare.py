"""Recompute endpoint results from actual runner executions, keeping every failure."""
from pathlib import Path
import csv,hashlib,json,re,sys
def read(path):return json.loads(Path(path).read_bytes())
def sha(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()
targets={(r[0],r[1]) for r in list(csv.reader(open('../../coverage-1213/gaps.csv',encoding='utf-8-sig')))[1:] if re.search(r'/(?:image|vision|business-task)',r[1])}
assert len(targets)==22
contract=read('scenarios.json')
steps=[(n,i,x)for n,g in contract['groups'].items()for i,x in enumerate(g,1)]
dirnames=sys.argv[1:] or ['.']
results={};out=Path(dirnames[0])
for run in dirnames:
    h=Path(run);res=read(h/'result.json');db=read(h/'db-check.json');clean=read(h/'cleanup.json')
    assert res['scenarioSHA256']==db['contract']==sha('scenarios.json') and res['collectionSHA256']==sha(h/'result-collection.json')
    assert len(steps)==len(res['executions'])==res['requests']
    assert sum(e['assertions'] for e in res['executions'])==res['assertions'] and all(e['assertions']>0 for e in res['executions'])
    success={key:[] for key in targets};failures=[];measurements=[]
    for idx,((name,i,t),e) in enumerate(zip(steps,res['executions']),1):
        assert idx==e['step']
        key=t['method'],t['route']
        if key in targets and not e['failed'] and e['status']<300 and e['code'] in [None,0]:
            success[key].append(idx)
        if e['failed']:
            failures.append(dict(step=idx,scenario=name,local=i,method=t['method'],route=t['route'],label=t['label'],expectedHttp=t['status'],expectedCode=t.get('code'),actualHttp=e['status'],actualCode=e['code'],observed=e['observed'],failedAssertions=e['failed']))
        if t['label'] in ('外储首次删除故障','故障后应持久化失败状态','外储恢复重试删除','历史错误重试','失败原任务','回读原执行','失败执行创建一次性重试','重试幂等不重复创建','采集列表核对重试配置'):
            measurements.append(dict(step=idx,expectation=t['label'],http=e['status'],code=e['code'],actual=e['observed'],passed=not e['failed']))
    assert len(measurements)==9
    gaps=[' '.join(k) for k,v in success.items() if not v]
    summary=dict(scenarioSHA256=res['scenarioSHA256'],collectionSHA256=res['collectionSHA256'],artifact=db['artifact'],groups=len(contract['groups']),requests=res['requests'],assertions=res['assertions'],failedAssertions=len(res['failures']),failedSteps=failures,successfulMappings=len(targets)-len(gaps),unmet=gaps,measurements=measurements,checks=db['checks'],cleanup=clean)
    results[run]=summary
    (h/'evidence.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
    with open(h/'routes.csv','w',encoding='utf-8-sig') as f:
        w=csv.writer(f);w.writerow(['方法','映射','正常响应且业务断言通过的步骤','本次失败步骤'])
        for m,p in sorted(targets):w.writerow([m,p,' '.join(map(str,success[(m,p)])),' '.join(str(e['step']) for e in failures if (e['method'],e['route'])==(m,p))])
    print(run,len(steps),res['assertions'],len(failures),len(res['failures']),gaps)
if len(results)>1:
    same=all(v==results[dirnames[0]] for v in results.values())
    print('same evidence',same)
    if not same:sys.exit(1)
