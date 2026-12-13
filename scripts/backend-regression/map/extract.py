from pathlib import Path
import sys, json, hashlib
raw=sys.stdin.buffer.read()
d=json.loads(raw)
targets=['/api/v1/device-map','/api/v1/device-map/position-at','/api/tianyan/v1/map-config','/tianyan/v1/map-config','/_AMapService/v3/log/init','/_AMapService/v3/direction/walking','/_AMapService/v3/assistant/coordinate/convert','/_AMapService/v4/map/styles']
missing=[p for p in targets if p not in d['paths'] or not d['paths'][p].get('get')]
assert not missing,missing
o={'openapi':d['openapi'],'info':{k:d['info'][k] for k in ['title','version']},'paths':{p:d['paths'][p] for p in targets},'components':{}}
def gather(v):
 if isinstance(v,list):
  for item in v:gather(item)
 elif isinstance(v,dict):
  if '$ref' in v:
   prefix,category,key=v['$ref'].split('/')[1:]
   assert prefix=='components'
   nodes=o['components'].setdefault(category,{})
   if key not in nodes:
    nodes[key]=d['components'][category][key];gather(nodes[key])
  for item in v.values():gather(item)
gather(o['paths'])
Path('openapi.json').write_text(json.dumps(o,ensure_ascii=False,indent=2)+'\n')
Path('openapi-origin.json').write_text(json.dumps({'source':'/v3/api-docs','sha256':hashlib.sha256(raw).hexdigest(),'targetMethods':len(targets),'sourcePaths':len(d['paths'])},indent=2)+'\n')
