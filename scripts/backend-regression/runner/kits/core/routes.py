import subprocess,re,sys,json,pathlib
container=sys.argv[1]
log=subprocess.check_output(['docker','logs',container],stderr=subprocess.STDOUT,text=True)
n=int(re.search(r"(\d+) mappings in 'requestMappingHandlerMapping'",log)[1])
routes=[]
count=0
for line in log.splitlines():
 if line.startswith('\t') and line.endswith(':'): owner=line.strip()[:-1]
 if not line.startswith('\t{'): continue
 count+=1
 method,paths,conditions,handler=re.fullmatch(r'\t\{(\w*) \[([^\]]+)\](.*?)\}: (.*)',line).groups()
 for path in paths.split(' || '):
  routes.append(dict(method=method or 'ANY',path=path,conditions=conditions.lstrip(', '),owner=owner,handler=handler))
assert count==n,(count,n)
routes.sort(key=lambda r:(r['path'],r['method']))
pathlib.Path('routes.json').write_text(json.dumps(routes,indent=2)+'\n')
print(n,len(routes))
