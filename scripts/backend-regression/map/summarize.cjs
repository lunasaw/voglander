const fs = require('node:fs')
const hash = path => require('node:crypto').createHash('sha256').update(fs.readFileSync(path)).digest('hex')
const {run} = JSON.parse(fs.readFileSync(process.argv[2]))
const integer = v => Number.isSafeInteger(v) ? v : null
const executions = run.executions.map((x, i) => ({
  code:(()=>{try{return integer(JSON.parse(Buffer.from(x.response.stream.data||x.response.stream).toString()).code)}catch{return null}})(),
  step: i+1, status: integer(x.response?.code), assertions: x.assertions?.length || 0,
  failed: x.assertions?.flatMap((a,j) => a.error ? [j+1] : []) || []
}))
const failures = run.failures.map(f => {
  const i = run.executions.findIndex(e => e.cursor.ref === f.cursor?.ref)
  return {step: i<0 ? null : i+1, status: executions[i]?.status ?? null,
    kind: ['AssertionError','TypeError','SyntaxError','ReferenceError','Error'].includes(f.error?.name) ? f.error.name : 'other'}
})
// Read only the logs of this temporary fixture in the isolated runner namespace.
const loc = '/runtime/home/logs/voglander'
const logCheck = (() => {
  const issued = new Set()
  for(const it of run.executions) {
    const bytes=it.response?.stream
    if(!bytes) continue
    let val
    try {val=JSON.parse(Buffer.from(bytes.data||bytes).toString()).data?.accessToken} catch {}
    if(typeof val==='string' && val.length>20)issued.add(val)
  }
  const secretVars=['QA_PASSWORD','MAP_MEMBER','MAP_A','MAP_B','MAP_ROUTE'].map(k=>process.env[k])
  const logFiles=fs.readdirSync(loc).filter(n=>/\.log($|\.)/.test(n))
  const buff=logFiles.map(n=>fs.readFileSync(loc+'/'+n))
  const allPlain=Buffer.concat(buff)
  const knownInputs=secretVars.every(v=>typeof v==='string'&&v.length>=8)
  const checks={
    logFiles:logFiles.length, errorLog: logFiles.some(n=>n.endsWith('-error.log')),infoLog:logFiles.some(n=>n.endsWith('-info.log')),
    issuedTokens:issued.size, knownInputs,
    exactTokenAbsent:![...issued].some(v=>allPlain.includes(v)),
    syntheticSecretsAbsent:knownInputs&&!secretVars.some(v=>allPlain.includes(v)),
    noAuthorizationTrace:!/\bBearer\s+[A-Za-z0-9_.-]{16,}/i.test(allPlain.toString('utf8')),
    noMapDenialTrace:!/DeviceMapController\.(?:at|overview|authorize)\b|DeviceMapController\$MapAccessDenied|MapAccessDeniedException/.test(allPlain.toString('utf8'))
  }
  checks.passed=checks.issuedTokens>=2 && checks.logFiles>=2 && checks.errorLog && checks.infoLog &&
    checks.exactTokenAbsent && checks.syntheticSecretsAbsent && checks.noAuthorizationTrace && checks.noMapDenialTrace
  return checks
})()
console.log(JSON.stringify({logCheck,scenarioSHA256:hash('scenarios.json'),collectionSHA256:hash('collection.json'), exitCode:Number(process.argv[3]),
  requests:integer(run.stats.requests.total),assertions:integer(run.stats.assertions.total),
  failures,executions},null,2))
