const http = require('node:http')
const assert = require('node:assert/strict')
const routes=['pauseStream','seekStream','setStreamSpeed','getMediaList','getApiList','addStreamProxy','delStreamProxy','addStreamPusherProxy','delStreamPusherProxy','getServerConfig','isMediaOnline']
routes.push('listStreamProxy')
const proxies = new Map()
const allowed=new Set(routes)
const values={
 getServerConfig:[{'general.mediaServerId':'qa-media','http.port':'19192','rtsp.port':'554','rtmp.port':'1935'}],
 getApiList:routes.map(q=>'/index/api/'+q),
 getMediaList:[{app:'live',stream:'qa',schema:'rtsp',vhost:'__defaultVhost__'}],
 addStreamProxy:{key:'__defaultVhost__/live/qa'},
 addStreamPusherProxy:{key:'push-synthetic'},
 delStreamProxy:{flag:true},delStreamPusherProxy:{flag:true}
}
http.createServer(async(req,res)=>{
 const u=new URL(req.url,'http://127.0.0.1')
 const op=u.pathname.replace(/^\/index\/api\//,'')
 let body=''; for await(const b of req)body+=b
 const ok=(mime,status,value)=>{res.writeHead(status,{'Content-Type':mime});res.end(value)}
 const fail=()=>ok('application/json',404,'{"code":-1}')
 let data=Object.fromEntries(u.searchParams)
 try{Object.assign(data,JSON.parse(body))}catch{if(!body.startsWith('v=0'))Object.assign(data,Object.fromEntries(new URLSearchParams(body)))}
 const log=(what,a)=>console.log(JSON.stringify({op:what,...a}))
 if (op==='/live/qa.live.flv' && u.searchParams.get('vhost')==='__defaultVhost__'){
  log('flv',{ok:true});return ok('video/x-flv',200,Buffer.from('464c5601050000000900000000','hex'))
 }
 if (op==='whep' && body.startsWith('v=0')&&req.headers['content-type']==='application/sdp'&&data.app==='live'&&data.stream==='qa'&&data.vhost==='__defaultVhost__'){
  log('whep',{ok:true});return ok('application/sdp',201,'v=0\r\ns=qa-answer\r\n')
 }
 if(!allowed.has(op)){log('unmatched',{path:u.pathname.slice(0,120)});return fail()}
 if (op==='addStreamProxy') {
  const key = [data.vhost,data.app,data.stream].join('/')
  assert.equal(key,values.addStreamProxy.key)
  proxies.set(key,values.addStreamProxy)
 }
 if (op==='delStreamProxy') values.delStreamProxy.flag=proxies.delete(data.key)
 if (op==='listStreamProxy') values.listStreamProxy=[...proxies.values()]
 log(op,Object.fromEntries(['pause','position','speed','app','stream','vhost','key','schema'].filter(k=>data[k]!==undefined).map(k=>[k,data[k]])))
 return ok('application/json',200,JSON.stringify({code:0,msg:'fixture',data:values[op]??'ok',online:true,result:true,exist:true}))
}).listen(19192,'127.0.0.1')
