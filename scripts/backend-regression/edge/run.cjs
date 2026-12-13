'use strict'
// Only reduced results leave this container. Requests, raw responses and Newman environments stay in memory.
const fs=require('node:fs')
const crypto=require('node:crypto')
const newman=require('newman')
const version=require('newman/package.json').version
if(version!=='6.2.3') throw Error('Newman 6.2.3 required')
const read=f=>fs.readFileSync(f)
const sha=v=>crypto.createHash('sha256').update(v).digest('hex')
const doc=JSON.parse(read('scenarios.json')), specs=Object.values(doc.groups).flat()
const collection=JSON.parse(read('collection.json'))
const env={qaUsername:read('/runtime/.edge-account').toString(),qaPassword:process.env.QA_PASSWORD,
  mapMember:process.env.MAP_MEMBER,mapSecA:process.env.MAP_A}
if(!env.qaUsername||!env.qaPassword||!env.mapMember||!/^[0-9a-f]{32}$/.test(env.mapSecA)) throw Error('missing fixture')
const inputs=[env.qaPassword,env.mapMember,env.mapSecA]
const mapFile='/runtime/home/.voglander/amap-settings'
const snapshots=[]
let requests=0
const endpoint='http://127.0.0.1:19091'
const runner=newman.run({collection,environment:{values:Object.entries(env).map(([key,value])=>({key,value,enabled:true}))},
  reporters:[],silent:true,timeout:180000,timeoutRequest:25000,timeoutScript:10000,
  ignoreRedirects:true,insecureFileRead:false},(error,summary)=>{
    if(error||!summary?.run){
      process.stdout.write(JSON.stringify({fatal:true,requestCount:requests}))
      process.exitCode=2
      return
    }
    const {run}=summary
    const tokens=new Set()
    const executions=run.executions.map((x,i)=>{
      const spec=specs[i], resp=x.response, body=Buffer.from(resp?.stream||[])
      const headers=key=>resp?.headers.get(key)||''
      let obj=null
      try{obj=JSON.parse(body.toString())}catch{}
      const token=obj?.data?.accessToken
      if(typeof token==='string'&&token.length>20)tokens.add(token)
      const isThumb=spec?.route==='/api/v1/images/{assetId}/thumbnail'
      const proxy=spec?.route?.startsWith('/_AMapService/')
      const actualUrl=x.request?.url?.toString()||''
      const routeOK=actualUrl.startsWith(endpoint+'/') && x.request?.method===spec?.method &&
        (spec?.path?.includes('{{')||actualUrl===endpoint+spec?.path)
      const errors=(x.assertions||[]).flatMap((a,j)=>a.error||a.skipped?[j+1]:[])
      const item={step:i+1,status:resp?.code??null,code:Number.isSafeInteger(obj?.code)?obj.code:null,routeOK,
        assertions:x.assertions?.length||0,failed:errors,requestError:!!x.requestError,
        requestSecretsAbsent:inputs.every(s=>!body.includes(s))}
      if(isThumb||proxy) {
        item.bytes=body.length
        item.noConditionalHeader=!x.request?.headers.has('If-None-Match')
        item.noResponseCredentials=![...tokens,...inputs].some(s=>body.includes(s)||JSON.stringify(resp?.headers?.toJSON()||[]).includes(s))
        if(spec.status>=400){
          item.noErrorCacheHeaders=['Cache-Control','ETag','Content-Disposition','Location'].every(k=>!resp?.headers.has(k))
          item.noImageLeak=!headers('Content-Type').toLowerCase().includes('image/') &&
            !body.includes(Buffer.from([0xff,0xd8,0xff])) && !body.includes(Buffer.from([0x89,0x50,0x4e,0x47]))
          if(isThumb) item.errorEnvelope=!!obj && obj.code===spec.code && obj.msg===spec.msg &&
            Object.keys(obj).sort().join(',')==='code,msg'
          if(proxy)item.emptyResponse=body.length===0
        }else if(isThumb){
          const checksum=sha(read('/runtime/objects/images/edge-private/positive.png'))
          item.etagMatchesSource=headers('ETag')==='"sha256:'+sha(checksum+'\ntable\nthumb-v1')+'"'
          item.validJpeg=body.length===Number(headers('Content-Length')) && body.length>4 &&
            body.subarray(0,3).toString('hex')==='ffd8ff'&&body.subarray(-2).toString('hex')==='ffd9'
        }
      }
      return item
    })
    const failures=run.failures.map(f=>{
      const i=run.executions.findIndex(x=>x.cursor.ref===f.cursor?.ref)
      return {step:i<0?null:i+1,kind:['AssertionError','TypeError','SyntaxError','ReferenceError','Error'].includes(f.error?.name)?f.error.name:'other'}
    })
    const loc='/runtime/home/logs/voglander'
    const names=fs.readdirSync(loc).filter(f=>/\.log($|\.)/.test(f))
    const logs=Buffer.concat(names.map(f=>read(loc+'/'+f)))
    const logCheck={logFiles:names.length,infoLog:names.some(n=>n.endsWith('-info.log')),errorLog:names.some(n=>n.endsWith('-error.log')),
      issuedTokens:tokens.size,exactTokenAbsent:![...tokens].some(s=>logs.includes(s)),
      syntheticSecretsAbsent:!inputs.some(s=>logs.includes(s)),noAuthorizationTrace:!/\bBearer\s+[A-Za-z0-9_.-]{16,}/i.test(logs.toString())}
    logCheck.passed=logCheck.infoLog&&logCheck.errorLog&&tokens.size>=2&&logCheck.exactTokenAbsent&&
      logCheck.syntheticSecretsAbsent&&logCheck.noAuthorizationTrace
    process.stdout.write(JSON.stringify({newman:version,scenarioSHA256:sha(read('scenarios.json')),
      collectionSHA256:sha(read('collection.json')),requests:run.stats.requests.total,assertions:run.stats.assertions.total,
      failures,executions,logCheck,mapSnapshots:snapshots},null,2)+'\n')
})
runner.on('request',()=>{
  requests++
  if(requests>=3&&requests<=8)
    snapshots.push({step:requests,sha256:fs.existsSync(mapFile)?sha(read(mapFile)):null})
})
