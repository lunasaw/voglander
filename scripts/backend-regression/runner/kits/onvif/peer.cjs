const fs=require('node:fs'),http=require('node:http')
const proxies=new Map(), metrics={},errs=[]
const count=k=>metrics[k]=(metrics[k]||0)+1
const local='http://127.0.0.1:19193/onvif/device_service'
function validate(ok,what){if(!ok)throw Error(what)}
async function request(req,res,data){
  const uri=new URL(req.url,'http://127.0.0.1'),op=uri.pathname.split('/').pop()
  const json=body=>{res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify(body))}
  if(uri.pathname==='/audit')return json({metrics,open:proxies.size,errs})
  if(uri.pathname==='/task-fixture/onvif-lab-person'){
    validate(req.method==='POST'&&req.headers['x-vision-token']===process.env.VOGLANDER_VISION_INTERNAL_TOKEN && req.headers['x-vision-mode']==='lab','workerHeaders')
    validate(data.equals(fs.readFileSync('/clips/still.jpg')),'snapshot')
    count('worker')
    return json({samples:[{occurredAt:req.headers['x-captured-at'],verdict:'HIT',score:0.9,box:{x:8,y:9,width:24,height:40}}]})
  }
  validate(/^\/index\/api\/[a-zA-Z_]+$/.test(uri.pathname),'path')
  const body=data.toString().trim()
  const params={...Object.fromEntries(uri.searchParams),...body.startsWith('{')?JSON.parse(body):Object.fromEntries(new URLSearchParams(body))}
  const {app,stream,vhost}=params
  const key=vhost+'/'+app+'/'+stream
  count(op)
  if(op==='searchOnvifDevice'){
    validate(+params.timeout_ms===2500,'timeout')
    const one={onvif_url:local,name:'V4 Synthetic Camera',hardware:'SYNTH-1'}
    return json({code:0,data:[one,one,{name:'out-of-scope',onvif_url:'http://192.0.2.15/onvif/device_service'}]})
  }
  if(op==='getStreamUrl')return json({code:0,url:'rtsp://127.0.0.1:18554/synth/main?fixture=private'})
  if(op==='getSnap'){
    validate(/127\.0\.0\.1:18554\/synth\/(main|sub)$/.test(params.url),'snapUrl')
    res.writeHead(200,{'Content-Type':'image/jpeg'});return res.end(fs.readFileSync('/clips/still.jpg'))
  }
  if(op==='getMediaList')return json({code:0,data:[...proxies.values()].filter(row=>(!app||row.app===app)&&(!stream||row.stream===stream))})
  if(op==='addStreamProxy'){
    const u=new URL(params.url)
    validate(u.protocol==='rtsp:'&&u.hostname==='127.0.0.1'&&u.port==='18554','source')
    validate(vhost==='__defaultVhost__'&&['onvif-preview','onvif-cloud','onvif-cloud-lab'].includes(app),'app')
    validate(/^([a-z_]+)?[a-f0-9]{32}$/.test(stream),'stream')
    validate(!proxies.has(key),'conflict')
    proxies.set(key,{app,stream,vhost,isRecordingMP4:false})
    return json({code:0,data:{key}})
  }
  if(op==='delStreamProxy'){
    const existed=proxies.delete(params.key)
    if(existed)count('removed')
    return json({code:0,flag:existed})
  }
  if(op==='startRecord'||op==='stopRecord'){
    const row=proxies.get(key)
    validate(row&&['onvif-cloud','onvif-cloud-lab'].includes(app)&&params.secret===process.env.VOG_ZLM_SECRET,'recordKey')
    row.isRecordingMP4=op==='startRecord'
    if(op==='stopRecord'){
      const dir='/clips/record/'+app+'/'+stream+'/2025-01-01'
      fs.mkdirSync(dir,{recursive:true})
      const file=dir+'/2025-01-01-12-00-00-1.mp4'
      fs.copyFileSync('/clips/test.mp4',file)
      fs.utimesSync(file,1735732802,1735732802)
    }
    return json({code:0,result:true})
  }
  if(op==='isMediaOnline'||op==='close_streams'){
    validate(app==='onvif-lab-device-archive'&&/^[a-f0-9]{32}$/.test(stream),'archive')
    const row=await fetch('http://127.0.0.1:19194/index/api/'+op,
      {method:'POST',body:new URLSearchParams({...params,secret:process.env.VOG_ZLM_SECRET}),signal:AbortSignal.timeout(2000)})
    const result=await row.json()
    validate(result.code===0,'archiveReply')
    if(result.online)count('liveArchive')
    if(op==='close_streams'){
      // Both a rejected token and a completed playback must leave no published RTSP source.
      let gone=false
      for(let i=0;i<6&&!gone;i++){
        if(i>0)await new Promise(done=>setTimeout(done,100))
        const state=await fetch('http://127.0.0.1:19194/index/api/isMediaOnline',{
          method:'POST',body:new URLSearchParams({app,stream,vhost,schema:'rtsp',secret:process.env.VOG_ZLM_SECRET}),signal:AbortSignal.timeout(1200)
        }).then(r=>r.json())
        gone=state.code===0&&state.online===false
      }
      validate(gone,'archiveStillOnline')
      count(metrics.liveArchive?'offlineAfterPlayback':'offlineAfterRejection')
    }
    return json(result)
  }
  if(op==='getServerConfig')return json({code:0,data:[{'general.mediaServerId':'zlm-product'}]})
  if(op==='getApiList')return json({code:0,data:['/index/api/getMediaList','/index/api/addStreamProxy']})
  return json({code:-1,msg:'unsupported'})
}
for(const port of [19192,18889]) http.createServer(async(req,res)=>{
  try{const chunks=[];for await(const c of req)chunks.push(c);await request(req,res,Buffer.concat(chunks))}
  catch(e){const reason=/^[A-Za-z]+$/.test(e.message)?e.message:'invalid';errs.push(reason);res.writeHead(400);res.end('invalid request')}
}).listen(port,'127.0.0.1')
