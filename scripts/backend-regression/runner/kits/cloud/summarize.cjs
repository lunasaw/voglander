const fs = require('node:fs')
const hash = path => require('node:crypto').createHash('sha256').update(fs.readFileSync(path)).digest('hex')
const {run} = JSON.parse(fs.readFileSync(process.argv[2]))
const integer = v => Number.isSafeInteger(v) ? v : null
const executions = run.executions.map((x, i) => ({
  errorKind: x.assertions?.some(a=>a.error) ? (()=>{try{const j=JSON.parse(Buffer.from(x.response.stream.data||x.response.stream).toString());const message=String(j.msg||"");if(message.includes("AjaxResult cannot be cast") && message.includes("ResponseEntity"))return "AjaxResultToResponseEntityCast";if(message.startsWith("400 BAD_REQUEST") && message.includes("无效的录像日期或设备"))return "WrappedBadRequest";if(message.startsWith("404 NOT_FOUND"))return "WrappedNotFound";return "Other";}catch{return "NonJson";}})():undefined,
  fileProof: /^.*GET \/api\/v1\/cloud-recordings\/file\//.test(x.item.name) && [200,206].includes(x.response?.code) ? (()=>{
    const b=Buffer.from(x.response.stream.data||x.response.stream);
    return {bytes:b.length,sha256:require("node:crypto").createHash("sha256").update(b).digest("hex"),hasFtyp:b.toString("ascii",4,8)==="ftyp"}
  })():undefined,
  bodyShape: x.assertions?.some(a=>a.error) ? (()=>{try{const body=JSON.parse(Buffer.from(x.response.stream.data||x.response.stream).toString());const arr=Array.isArray(body.data)?body.data:body.data?.items;return {type:typeof body.data,count:arr?.length,keys:body.data&&typeof body.data==='object'?Object.keys(body.data).slice(0,14):[],status:arr?.map(x=>x.status)}}catch{return {kind:'non-json'}}})() : undefined,
  code:(()=>{try{return integer(JSON.parse(Buffer.from(x.response.stream.data||x.response.stream).toString()).code)}catch{return null}})(),
  step: i+1, status: integer(x.response?.code), assertions: x.assertions?.length || 0,
  failed: x.assertions?.flatMap((a,j) => a.error ? [j+1] : []) || []
}))
const failures = run.failures.map(f => {
  const i = run.executions.findIndex(e => e.cursor.ref === f.cursor?.ref)
  return {step: i<0 ? null : i+1, status: executions[i]?.status ?? null,
    kind: ['AssertionError','TypeError','SyntaxError','ReferenceError','Error'].includes(f.error?.name) ? f.error.name : 'other'}
})
console.log(JSON.stringify({scenarioSHA256:hash('scenarios.json'),collectionSHA256:hash('collection.json'), exitCode:Number(process.argv[3]),
  requests:integer(run.stats.requests.total),assertions:integer(run.stats.assertions.total),
  failures,executions},null,2))
