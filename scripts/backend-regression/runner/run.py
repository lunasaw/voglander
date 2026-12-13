#!/usr/bin/env python3
"""Run the frozen Voglander HTTP cases, verify each test count and audit the state.
All services live in disposable, unexposed Docker networks. No existing site is used.
"""
from pathlib import Path
from compare import fingerprint
from observe import capture_kit, select_node
import argparse, hashlib, json, os, re, secrets, shutil, subprocess, sys, time, traceback
from datetime import datetime, timezone

ROOT = Path(__file__).resolve().parent
KITS = ROOT / 'kits'
CONTRACT = '0b233d2dfc9e200dc7375039db2d908582ddc1182e3f94d1b488fe022b500de1'
SIZES = {
 'core': (96,1123,3612), 'settings': (38,458,1637), 'onvif':(9,209,636),
 'gb':(8,128,376), 'business':(6,109,362), 'media':(5,88,263), 'cloud':(1,24,67),
 'onvif-repro':(1,15,46),
}
def check(value, text):
    if not value:
        raise ValueError(text)
def sha(path):
    h=hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda:f.read(1024*1024),b''):
            h.update(chunk)
    return h.hexdigest()
def read(path):
    return json.loads(path.read_bytes())
def save(path, data):
    tmp=path.with_suffix('.part')
    tmp.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    tmp.replace(path)
def stamp():
    return datetime.now(timezone.utc).isoformat(timespec='seconds')
def verify_inputs():
    check(not sys.flags.optimize,'Assertions are required, disable Python -O and PYTHONOPTIMIZE')
    check(sha(ROOT/'backend-contract.json')==CONTRACT,'contract checksum')
    for key,spec in read(ROOT/'backend-contract.json')['contracts'].items():
        check(sha(KITS/key)==spec['sha256'] and read(KITS/key)==spec['input'],'contract mismatch '+key)
    for file,expected in read(ROOT/'checksums.json').items():
        path=ROOT/file
        check(path.resolve().is_relative_to(ROOT) and not path.is_symlink(),'file outside runner')
        check(sha(path)==expected,'changed input '+file)
def evidence_dir(key, d):
    if key.startswith('onvif') or key=='media':
        [report]=list((d/'runs').glob('*/result.json'))
        return report.parent
    return d/'evidence' if key in ('cloud','business') else d
def validate_part(source,collection,result,group_defs,subset=False):
    catalog=read(ROOT/'apifox.json')['groups']
    doc=read(result)
    check(doc['scenarioSHA256']==sha(source) and doc['collectionSHA256']==sha(collection),'digest mismatch')
    compiled=read(collection)['item']
    check(list(group_defs)==[g['name'] for g in compiled],'group order')
    check(group_defs==read(source)['groups'],'modified group')
    size=sum(map(len,group_defs.values()))
    check(len(doc['executions'])==doc['requests']==size,'missing request')
    i=0
    groups={}
    failure_steps=[]
    for g in compiled:
        name=g['name']
        steps=group_defs[name]
        check(len(steps)==len(g['item']),'missing compiled step')
        if not subset:
            check([fingerprint(s) for s in g['item']]==catalog[name]['steps'],'Apifox request or test changed: '+name)
        n=0
        failed=[]
        for j,(src,item) in enumerate(zip(steps,g['item']),1):
            e=doc['executions'][i]
            i+=1
            req=item['request']
            check(req['method'].upper()==src['method'].upper() and req['url']=='http://127.0.0.1:19091'+src['path'],'unexpected target')
            tests=sum('\n'.join(ev['script']['exec']).count('pm.test(') for ev in item['event'] if ev['listen']=='test')
            check(tests>=2 and e['step']==i,'malformed or missing tests')
            if e['failed'] or e['assertions']!=tests or e['status']!=src['status'] or (src.get('code') is not None and e.get('code')!=src['code']):
                failed.append(j)
                failure_steps.append(i)
            n+=e['assertions']
        groups[name]={'requests':len(steps),'assertions':n,'failedSteps':failed}
    check(sum(v['assertions'] for v in groups.values())==doc['assertions'],'test count')
    return dict(groups=groups,requests=i,assertions=doc['assertions'],failures=len(doc['failures']),failedSteps=failure_steps,
        scenarioSHA256=doc['scenarioSHA256'],collectionSHA256=doc['collectionSHA256'],resultSHA256=sha(result),
        passed=doc['exitCode']==0 and not failure_steps and not doc['failures'])
def validate(key,d,expected_jar):
    meta='contract.json' if key=='settings' else ('repro.json' if key=='onvif-repro' else 'scenarios.json')
    original=KITS/key.split('-')[0]/meta
    check(sha(d/meta)==sha(original),'case was modified')
    src=read(original)
    defs=src['groups']
    if key!='onvif-repro':
        order=[g for v in src['phaseOrder'].values() for g in v] if key=='settings' else list(defs)
        check(order==read(ROOT/'apifox.json')['order'][key],'suite order changed')
    parts={}
    base=evidence_dir(key,d)
    if key=='settings':
        base=d/'stages'
        for phase,names in src['phaseOrder'].items():
            p=base/phase
            parts[phase]=validate_part(p/'scenarios.json',p/'collection.json',p/'result.json',{k:defs[k] for k in names})
        summary=read(base/'summary.json')
        check(summary['contract']==sha(original) and summary['checks']['bindings']==0 and summary['checks']['integrity']=='ok' and summary['checks']['removedIsolatedInstances'],'settings audit')
        check(sorted(g for part in src['phaseOrder'].values() for g in part)==sorted(defs),'settings phase coverage')
    else:
        inp=d/meta if key=='business' else base/'scenarios.json'
        check(sha(inp)==sha(original),'test input mismatch')
        coll=base/('result-collection.json' if key=='business' else 'collection.json')
        parts[key]=validate_part(inp,coll,base/'result.json',defs,subset=key=='onvif-repro')
    extra={}
    if key in ('media','core'):
        extra['teardown']=all(read(base/'teardown.json').values())
    if key=='core':
        extra['sse']=read(d/'sse.json')['ping']
        extra['db']=not read(d/'db-check.json')['unexpected']
        extra['cleanup']=all(read(d/'cleanup.json').values())
        logout=read(d/'logout.json')
        extra['sessions']=logout['testAccountRemoved'] and all(logout[u]['logoutAcknowledged'] and logout[u]['anonymousRejected'] and logout[u]['readableAfterLogout'] is False for u in ('admin','member'))
        extra['routeCount']=len(read(d/'coverage.json'))==430
    elif key=='business':
        db=read(base/'db-check.json')
        extra.update(db['checks'])
        extra['jar']=db['artifact']==expected_jar
        extra['routes']=not read(base/'evidence.json')['unmet']
        extra['teardown']=read(base/'cleanup.json')['backendRemoved'] and read(base/'cleanup.json')['redisRemoved']
    elif key=='media':
        extra.update(read(base/'audit.json')['checks'])
    elif key.startswith('onvif'):
        sm=read(base/'summary.json')
        extra.update(sm['conditions'])
        extra['teardown']=all(read(base/'teardown.json').values())
        extra['jar']=sm['candidateSHA256']==expected_jar
    elif key=='cloud':
        sm=read(base/'summary.json')
        clean=read(base/'cleanup.json')
        rp=base/'minimal'
        check(sha(rp/'scenarios.json')==sha(d/'repro.json'),'invalid clip reproduction')
        mini=validate_part(rp/'scenarios.json',rp/'collection.json',rp/'result.json',read(d/'repro.json')['groups'],subset=True)
        extra.update(minimal=mini['passed'] and mini['requests']==8)
        extra.update(clips=sm['passed'],jar=sm['jar']==expected_jar,teardown=clean['removedClipVolume'] and clean['removedContainers'])
    elif key=='gb':
        sm=read(base/'summary.json')
        extra.update(positive=sm['positiveRoutes']==28,jar=sm['jar']==expected_jar,teardown=read(base/'cleanup.json')['containersRemoved'])
    else:
        extra.update({k:v for k,v in summary['checks'].items() if isinstance(v,bool)})
    nums=[sum(len(v['groups']) for v in parts.values())]+[sum(v[k] for v in parts.values()) for k in ('requests','assertions')]
    return dict(groupCount=nums[0], requests=nums[1], assertions=nums[2], failures=sum(v['failures'] for v in parts.values()),
                failedSteps=sum(len(v['failedSteps']) for v in parts.values()), checks=extra, sourceSHA256=sha(original), stages=parts,
                expectedCounts=tuple(nums)==SIZES[key], passed=all(extra.values()) and tuple(nums)==SIZES[key] and all(v['passed'] for v in parts.values()))

def main():
    os.umask(0o077)
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--jar',required=True,type=Path)
    p.add_argument('--sha256',required=True)
    identity=p.add_mutually_exclusive_group(required=True)
    identity.add_argument('--commit')
    identity.add_argument('--tree',help='pre-commit checks only, receipt still requires a full approved commit')
    p.add_argument('--newman',type=Path,default=ROOT/'node_modules',help='directory containing newman 6.2.3')
    p.add_argument('--out',required=True,type=Path)
    p.add_argument('--only',default=','.join(SIZES),help='comma-separated suite keys: '+','.join(SIZES))
    a=p.parse_args()
    revision=a.commit or a.tree
    selected=a.only.split(',')
    check(len(set(selected))==len(selected) and set(selected)<=set(SIZES),'suite list')
    verify_inputs()
    node=os.getenv('VGL_NODE')
    capture=os.getenv('VOG_APIFOX_CAPTURE_SHAPES','0')
    check(capture in ('0','1'),'VOG_APIFOX_CAPTURE_SHAPES must be 0 or 1')
    jar=a.jar.resolve(strict=True)
    modules=a.newman.resolve(strict=True)
    check(re.fullmatch('[a-f0-9]{40}',revision),'full git revision required')
    check(re.fullmatch('[a-f0-9]{64}',a.sha256) and sha(jar)==a.sha256,'candidate SHA256')
    check(read(modules/'newman/package.json')['version']=='6.2.3','newman version')
    check(os.access(modules/'.bin/newman',os.X_OK),'newman binary')
    out=a.out.resolve()
    check(not any(':' in str(x) for x in [jar,modules,out]),'invalid Docker mount name')
    check(not out.is_relative_to(KITS),'output must be outside the templates')
    for app in ['bash','node','docker','shasum','openssl','python3']:
        check(shutil.which(app),app+' unavailable')
    subprocess.run(['docker','version','--format','{{.Server.Version}}'],check=True,stdout=subprocess.DEVNULL)
    out.mkdir(parents=True,exist_ok=False)
    work=out/'work'
    work.mkdir()
    shutil.copytree(KITS/'coverage-1213',out/'coverage-1213')
    summary=dict(started=stamp(),commit=a.commit,tree=a.tree,jarSHA256=a.sha256,contractSHA256=CONTRACT,
                 runnerSHA256=sha(ROOT/'checksums.json'),selected=selected,results={},passed=False,
                 captureShapes=capture=='1', nodeImage=node)
    index=out/'summary.json'
    save(index,summary)
    for key in selected:
        print(stamp(),key,'start',flush=True)
        start=time.monotonic()
        d=work/key
        item={'passed':False}
        summary['results'][key]=item
        try:
            check(sha(jar)==a.sha256,'candidate changed')
            shutil.copytree(KITS/key.split('-')[0],d)
            if node:
                check(select_node(d,node)>0,'Missing Node launcher: '+key)
            if capture=='1':
                capture_kit(d)
            if key=='cloud':
                # The media fixture container reads these immutable files as a non-root user.
                (d/'clips').chmod(0o755)
                for clip in (d/'clips').glob('*.mp4'):
                    clip.chmod(0o644)
            if key=='gb':
                (d/'media-peer').chmod(0o700)
            env={k:v for k,v in os.environ.items() if k in ('VGL_RUNTIME','HOME','PATH','TMPDIR','LANG','LC_ALL','USER','DOCKER_HOST','DOCKER_CONTEXT','DOCKER_CONFIG','DOCKER_CERT_PATH','DOCKER_TLS_VERIFY')}
            env.update(VGL_JAR=str(jar),VGL_SHA=a.sha256,VGL_NEWMAN=str(modules),
              TESTED_COMMIT=revision,QA_PASSWORD='Qa7!'+secrets.token_hex(12),
              V4_JAR=str(jar),V4_NEWMAN=str(modules),CANDIDATE_JAR=str(jar),V4_PROVE_REPRO='1',
              PYTHONDONTWRITEBYTECODE='1',PYTHONUTF8='1')
            cmd=['bash','verify.sh']
            if key=='settings':
                cmd=['python3','-u','replay.py','stages']
            if key=='onvif-repro':
                cmd.append('--repro')
            if key in ('business','cloud'):
                cmd.append('evidence')
            with (out/(key+'.log')).open('xb') as f:
                item['exitCode']=subprocess.call(cmd,cwd=d,env=env,stdout=f,stderr=subprocess.STDOUT)
            item.update(validate(key,d,a.sha256))
            item['passed']=item['passed'] and item['exitCode']==0 and sha(jar)==a.sha256
        except Exception as exc:
            item.update(passed=False,error=type(exc).__name__)
            with (out/(key+'.error')).open('x') as f:
                traceback.print_exc(file=f)
        item['seconds']=round(time.monotonic()-start,1)
        save(index,summary)
        print(stamp(),key,('OK' if item['passed'] else 'FAILED'),item.get('requests'),item.get('assertions'),item['seconds'],flush=True)
    verify_inputs()
    summary['finished']=stamp()
    summary['passed']=all(v['passed'] for v in summary['results'].values()) and sha(jar)==a.sha256
    summary['totals']={k:sum(v.get(k,0) for name,v in summary['results'].items() if not name.endswith('-repro'))
                       for k in ('groupCount','requests','assertions','failures','failedSteps')}
    summary['allSuites']=set(selected)==set(SIZES)
    save(index,summary)
    print(summary['totals'],flush=True)
    return 0 if summary['passed'] else 1
if __name__=='__main__':
    sys.exit(main())
