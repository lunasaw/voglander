"""Read the real API after the synthetic registry and encrypted file were removed."""
import os,json,http.client
c=http.client.HTTPConnection('127.0.0.1',19091,timeout=15)
def request(method,url,status=200,body=None,headers=None):
 c.request(method,url,headers=headers or {},body=body)
 r=c.getresponse();data=r.read()
 assert r.status==status,(url,r.status)
 if not data:return None
 doc=json.loads(data)
 assert doc['code']==0
 return doc.get('data')
user=request('POST','/auth/login',body=json.dumps({'username':'admin','password':os.environ['QA_PASSWORD']}),headers={'Content-Type':'application/json'})
auth={'Authorization':'Bearer '+user['accessToken']}
map_data=request('GET','/api/v1/device-map',headers=auth)
assert map_data['devices']==[] and map_data['webKey']==''
assert request('GET','/api/v1/device-map/position-at?source=camera&millis=1736812800000',headers=auth)==None
for url in ['/api/tianyan/v1/map-config','/tianyan/v1/map-config']:
 assert request('GET',url,headers=auth)=={'reason':'MAP_NOT_CONFIGURED'}
assert request('GET','/_AMapService/v3/log/init',503)==None
request('POST','/auth/logout',headers=auth)
print(json.dumps(dict(inventoryEmpty=True,historyEmpty=True,mapNotConfigured=True,bothAliases=True,proxyUnavailable=True)))
