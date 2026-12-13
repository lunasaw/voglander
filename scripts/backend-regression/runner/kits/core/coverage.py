import json,re,sys,collections
from pathlib import Path
g=json.load(open('scenarios.json'))['groups']
routes=json.load(open('routes.json'))
def pattern(p):
 out='';end=0
 for m in re.finditer(r'\{[^}]+\}|\*\*',p):
  out+=re.escape(p[end:m.start()])+('[^/]+' if m[0]!='**' else '.+')
  end=m.end()
 return out+re.escape(p[end:])
routes=[r for r in routes if not re.match('^/(error$|swagger-ui|v3/api-docs)',r['path'])]
routes.sort(key=lambda r:('**' in r['path'],r['path'].count('{'),r['path']))
for r in routes:r['checks']=[];r['re']=re.compile(pattern(r['path']))
bad=set()
if len(sys.argv)>1:
 report=json.load(open(sys.argv[1]));bad={f['step'] for f in report['failures']}
 assert report['requests']==sum(map(len,g.values()))
idx=0
for k,steps in g.items():
 for step in steps:
  idx+=1
  if step['method']=='OPTIONS':continue
  p=step['path'].split('?')[0].replace('%60','`')
  candidates=[r for r in routes if r['method'] in (step['method'],'ANY') and r['re'].fullmatch(p)]
  if not candidates: print('unmapped',idx,p);continue
  r=candidates[0]
  status=step['status'];code=step.get('code')
  level='failed' if idx in bad else 'denied' if status in (401,403) or code in (401,403,600106) else 'error' if status>=400 or isinstance(code,int) and code not in (0,200) else 'response'
  r['checks'].append(dict(step=idx,scenario=k,level=level))
for r in routes:
 del r['re']
 r['best']=max((s['level'] for s in r['checks']),key=['failed','denied','error','response'].index,default='none')
 if r['best']=='none': print('missing',r['method'],r['path'])
print(len(g),idx,len(routes),collections.Counter(r['best'] for r in routes))
Path('coverage.json').write_text(json.dumps(routes,ensure_ascii=False,indent=2))
