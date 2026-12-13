"""Loopback-only HTTPS upstream. Never logs query strings, raw headers or secrets."""
import json, os, ssl
from http.server import BaseHTTPRequestHandler,HTTPServer
from urllib.parse import urlsplit,parse_qs
SITES={
 '/v3/log/init':('restapi.amap.com',{'platform':'JS'}),
 '/v3/direction/walking':('restapi.amap.com',{'origin':'121.43,31.21','destination':'121.44,31.22'}),
 '/v3/assistant/coordinate/convert':('restapi.amap.com',{'locations':'121.43,31.21','coordsys':'gps'}),
 '/v4/map/styles':('webapi.amap.com',{'style':'night','callback':'audit.styles'}),
}
SAMPLES={'map_test_A':(1,os.environ['MAP_A']),'map_test_B':(2,os.environ['MAP_B'])}
class Mock(BaseHTTPRequestHandler):
 def log_message(self,*_):pass
 def do_GET(self):
  try:
   target=urlsplit(self.path);path=target.path
   host,criteria=SITES[path]
   assert self.headers['Host']==host and self.connection.sni==host
   assert 'Authorization' not in self.headers and 'Cookie' not in self.headers
   q=parse_qs(target.query,keep_blank_values=True,strict_parsing=True)
   assert all(len(v)==1 for v in q.values())
   data={k:v[0] for k,v in q.items()}
   epoch,secret=SAMPLES[data.pop('key')]
   assert data.pop('jscode')==secret
   kind=data.pop('fixture','ok')
   assert data==criteria and kind in ('ok','unavailable','html','binary','redirect')
   if path.endswith('/walking'):
    assert self.headers['Origin']=='http://127.0.0.1:19091'
    assert self.headers['Referer']=='http://127.0.0.1:19091/'
   else:assert 'Origin' not in self.headers and 'Referer' not in self.headers
  except Exception:
   print(json.dumps({'verified':False}),flush=True)
   self.reply(400,'text/plain',b'rejected');return
  print(json.dumps(dict(verified=True,path=path,epoch=epoch,kind=kind,tls=self.connection.version())),flush=True)
  if kind=='unavailable':self.reply(503,'application/json',b'{"provider":"busy"}')
  elif kind=='html':self.reply(200,'text/html',b'<html>not available</html>')
  elif kind=='binary':self.reply(200,'application/octet-stream',b'not-for-styles')
  elif kind=='redirect':self.reply(302,'text/plain',b'not followed')
  elif path.endswith('/init'):self.reply(200,'application/octet-stream',f'init-ok-{epoch}'.encode())
  elif path.endswith('/styles'):self.reply(200,'application/javascript',('audit.styles({"style":"night","epoch":'+str(epoch)+'});').encode())
  else:
   payload={'status':'1','epoch':epoch}
   if path.endswith('/walking'):payload['route']={'distance':'1200'}
   else:payload['locations']='121.4302,31.2101'
   self.reply(200,'application/json',json.dumps(payload).encode())
 def reply(self,code,mime,payload):
  self.send_response(code);self.send_header('Content-Type',mime)
  if code==302:self.send_header('Location','/not-followed')
  self.send_header('Content-Length',str(len(payload)));self.end_headers();self.wfile.write(payload)
context=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain('/tls/cert.pem','/tls/key.pem')
def sni(sock,name,ctx):sock.sni=name
context.set_servername_callback(sni)
server=HTTPServer(('127.0.0.1',443),Mock)
server.socket=context.wrap_socket(server.socket,server_side=True)
print('ready',flush=True)
server.serve_forever()
