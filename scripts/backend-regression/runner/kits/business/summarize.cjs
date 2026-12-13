const fs = require('node:fs')
const hash = path => require('node:crypto').createHash('sha256').update(fs.readFileSync(path)).digest('hex')
const {run} = JSON.parse(fs.readFileSync(process.argv[2]))
const integer = v => Number.isSafeInteger(v) ? v : null
function observable(res){
 try{
   const obj=JSON.parse(Buffer.from(res.stream.data||res.stream).toString())
   const d=obj?.data
   const keep={}
   if(Number.isInteger(obj.code) && typeof obj.msg==='string' && /^(原任务payload不能为空|图像存储删除失败|图像资产状态不允许该操作|业务任务当前不可重试|业务任务状态不允许该操作|图像资产已删除|版本已存在、状态或修订冲突|操作成功)$/.test(obj.msg))keep.msg=obj.msg
   if(typeof d==='boolean')keep.accepted=d
   for(const field of ['status','state','total','revision','version','scheduleVersion','plannedCount','failedCount','cancelledCount','attemptCount','maxAttempts','failureCode','retryable']){
     if(d && (typeof d[field]==='number'||typeof d[field]==='boolean'||(typeof d[field]==='string'&&/^[A-Z0-9._-]{1,40}$/.test(d[field]))))keep[field]=d[field]
   }
   return keep
 }catch{return {}}
}
const executions = run.executions.map((x, i) => ({
  code:(()=>{try{return integer(JSON.parse(Buffer.from(x.response.stream.data||x.response.stream).toString()).code)}catch{return null}})(),
  observed:observable(x.response), step: i+1, status: integer(x.response?.code), assertions: x.assertions?.length || 0,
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
