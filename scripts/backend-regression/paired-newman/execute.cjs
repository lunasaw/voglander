const assert = require('node:assert/strict')
const newman = require('newman')
const fs = require('fs')
const sha = v=>require('node:crypto').createHash('sha256').update(v).digest('hex')
const bytes = fs.readFileSync('/src.json')
assert.equal(sha(bytes),process.env.INPUT_SHA)
const loaded = JSON.parse(bytes)
const defs = loaded.pairedScenarios
assert.equal(loaded.projectId, 6629203)
assert.equal(loaded.branchId, 6336767)
assert.deepEqual(defs.map(x=>x.id),[9148642,9148643,9148644])
const base='http://127.0.0.1:19091'
const refs=[]
function convert(s, index, id){
  let x=s.customHttpRequest
  assert.ok(s.type==='customHttp'&&!s.disable&&s.number===index+1&&x.path.startsWith('/')&&!x.path.startsWith('//')&&!x.path.includes('..'))
  assert.ok(['post','get','delete','put'].includes(x.method))
  assert.ok(['none','application/json'].includes(x.requestBody.type))
  assert.ok(!x.parameters.cookie.length&&!x.parameters.path.length&&!x.parameters.query.length)
  assert.ok(x.parameters.header.every(h=>['authorization','idempotency-key'].includes(h.name.toLowerCase())))
  const header=x.parameters.header.filter(h=>h.enable).map(h=>({key:h.name,value:h.value}))
  let request={url:base+x.path,method:x.method.toUpperCase(),header}
  if(x.requestBody.type!=='none'){
    header.push({key:'Content-Type',value:x.requestBody.type})
    request.body={mode:'raw',raw:x.requestBody.data}
  }
  const event=[]
  for (const [action,processors] of [['prerequest',x.preProcessors],['test',x.postProcessors]]) {
    for (const p of processors){assert.ok(p.enable&&p.type==='customScript');event.push({listen:action,script:{type:'text/javascript',exec:[p.data]}})}
  }
  refs.push({scenario:id,ref:s.id,endpointId:s.endpointId,rule:s.mockId,tests:x.postProcessors.reduce((n,p)=>n+(p.data.match(/pm\.test\(/g)||[]).length,0)})
  return {name:s.name,request,event}
}
const collection={info:{name:'287',schema:'https://schema.getpostman.com/json/collection/v2.1.0/collection.json'},item:defs.map(d=>({name:d.name,item:d.steps.map((s,i)=>convert(s,i,d.id))}))}
assert.equal(refs.length, 60)
assert.equal(refs.reduce((n, step) => n + step.tests, 0), 228)
newman.run({collection,environment:{values:[{key:'qaPassword',value:process.env.QA_PASSWORD,enabled:true}]},reporters:[],silent:true,timeout:240000,timeoutRequest:18000,timeoutScript:7500,insecureFileRead:false,ignoreRedirects:true},(error,summary)=>{
 if(error||!summary?.run)throw Error('Newman failed before completion')
 const {run}=summary
 const executions=run.executions.map((e,i)=>{
    let data={};try{data=JSON.parse(Buffer.from(e.response?.stream||[]).toString())}catch{}
    return {...refs[i],status:e.response?.code,code:data?.code,assertions:e.assertions?.length||0,
      ordered:e.item?.name===defs.flatMap(g=>g.steps)[i]?.name,
      failed:(e.assertions||[]).flatMap((a,j)=>(a.error||a.skipped)?[{number:j+1,assertion:a.assertion}]:[])}
 })
 const out={input:sha(bytes),newman:require('newman/package.json').version,expected:refs.length,actual:executions.length,
   failures:run.failures.length,assertions:run.stats.assertions.total,executions}
 console.log(JSON.stringify(out,null,2))
 if(out.failures||out.expected!==out.actual||executions.some(e=>!e.ordered||e.tests!==e.assertions||e.failed.length))process.exitCode=1
})
