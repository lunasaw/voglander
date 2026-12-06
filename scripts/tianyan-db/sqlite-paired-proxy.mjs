import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';

const dist = path.resolve(process.env.TY_FRONTEND_DIST ?? '');
if (!process.env.TY_FRONTEND_DIST || !fs.existsSync(path.join(dist, 'index.html'))) throw Error('Missing pinned production dist');
const mime={'.html':'text/html; charset=utf-8','.js':'application/javascript','.css':'text/css','.json':'application/json','.png':'image/png','.ico':'image/x-icon','.svg':'image/svg+xml','.woff2':'font/woff2'};
http.createServer((req,res)=>{
  let url;
  try { url=new URL(req.url,'http://127.0.0.1'); } catch { res.writeHead(400).end(); return; }
  if(url.pathname.startsWith('/api/')) {
    const target=url.pathname.startsWith('/api/tianyan/')?url.pathname:url.pathname.slice(4);
    const upstream=http.request({hostname:'127.0.0.1',port:28281,method:req.method,path:target+url.search,headers:req.headers},r=>{
      res.writeHead(r.statusCode,r.headers);r.pipe(res);
    });
    res.on('close',()=>upstream.destroy());
    upstream.on('error',()=>{if(!res.headersSent)res.writeHead(502);res.end();});
    req.pipe(upstream);return;
  }
  let f=path.resolve(dist,'.'+url.pathname);
  if(!f.startsWith(dist+'/')&&f!==dist){res.writeHead(403).end();return;}
  if(!fs.existsSync(f)||!fs.statSync(f).isFile()) f=path.join(dist,'index.html');
  res.setHeader('Content-Type',mime[path.extname(f)]??'application/octet-stream');
  fs.createReadStream(f).pipe(res);
}).listen(28381,'127.0.0.1');
