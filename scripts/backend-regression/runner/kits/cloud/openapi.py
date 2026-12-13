import json,sys,hashlib
from pathlib import Path
src=Path(sys.argv[1]);dst=Path(sys.argv[2])
doc=json.loads(src.read_bytes())
PREFIX='/api/v1/cloud-recordings/'
known={'list':'get','timeline':'get','grant':'post','file/{key}':'get'}
paths={p:v for p,v in doc['paths'].items()if p.startswith(PREFIX)}
assert set(paths)=={PREFIX+k for k in known},list(paths)
assert all(method in paths[PREFIX+k]for k,method in known.items())
fragment={'openapi':doc['openapi'],'info':{'title':'Voglander GB 云录像增量','version':doc['info']['version']},'paths':paths,'components':{}}
if 'security' in doc:fragment['security']=doc['security']
def walk(val):
 if isinstance(val,list):
  for item in val:walk(item)
 if not isinstance(val,dict):return
 if '$ref' in val:
  ref=val['$ref'].split('/')
  assert len(ref)==4 and ref[:2]==['#','components'],ref
  add(*ref[2:])
 if isinstance(val.get('security'),list):
  for item in val['security']:
   for name in item:add('securitySchemes',name)
 for child in val.values():walk(child)
def add(kind,name):
 coll=fragment['components'].setdefault(kind,{})
 if name not in coll:
  coll[name]=doc['components'][kind][name]
  walk(coll[name])
walk(paths);walk({'security':fragment.get('security',[])})
dst.write_text(json.dumps(fragment,ensure_ascii=False,indent=2)+'\n')
print('GB cloud OpenAPI',len(paths),'paths',[(k,len(v))for k,v in fragment['components'].items()])
print('source sha256',hashlib.sha256(src.read_bytes()).hexdigest())
