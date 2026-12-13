const fs=require('node:fs'),hash=f=>require('node:crypto').createHash('sha256').update(fs.readFileSync(f)).digest('hex')
const newman=require('newman')
if(!process.env.qaPassword||!process.env.qaCameraPassword)throw Error('Missing isolated credentials')
const envVar=['qaPassword','qaCameraPassword'].map(key=>({key,value:process.env[key]}))
const waitForCamera=require('./probe.cjs'),cameraReadiness=[]
const runner=newman.run({collection:JSON.parse(fs.readFileSync('collection.json')),envVar,ignoreRedirects:true,timeoutRequest:25000,timeoutScript:10000,silent:true},(err,summary)=>{
  if(err)throw Error('collection failed')
  const run=summary.run
  const executions=run.executions.map((e,i)=>{
   let code=null
   try{const c=JSON.parse(e.response.stream.toString()).code;if(Number.isSafeInteger(c))code=c}catch{}
   return {code,step:i+1,status:e.response?.code??null,assertions:e.assertions?.length||0,failed:e.assertions?.flatMap((a,j)=>a.error?[j+1]:[])||[]}
  })
  const failures=run.failures.map(x=>({step:run.executions.findIndex(e=>e.cursor.ref===x.cursor?.ref)+1,kind:x.error?.name||'other',test:x.error?.test||''}))
  const exitCode=failures.length?1:0
  console.log(JSON.stringify({scenarioSHA256:hash("scenarios.json"),collectionSHA256:hash("collection.json"),exitCode,requests:run.stats.requests.total,assertions:run.stats.assertions.total,failures,executions,cameraReadiness},null,2))
})

runner.on('beforeItem',(err,args)=>{
  if(err||!args||!args.item)return
  const name=args.item.name
  if(name.startsWith('核实录像已启动 POST /api/v1/onvif/devices/')&&name.endsWith('/recordings/jobs/state')){
    let sample
    try {sample=waitForCamera()}catch {sample={step:103,ready:false,reason:'probeError'}}
    cameraReadiness.push(sample)
    console.error('Camera readiness',JSON.stringify(sample))
  }
})
