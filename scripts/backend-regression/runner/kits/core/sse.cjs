// Keep session values entirely in the isolated runner.
const assert=require('node:assert/strict')
const base='http://127.0.0.1:19091'
async function run(){
 const response=await fetch(base+'/auth/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({username:'admin',password:process.env.QA_PASSWORD})})
 const token=(await response.json()).data.accessToken
 assert(token)
 const ac=new AbortController(), timer=setTimeout(()=>ac.abort(),50000)
 try{
  const s=await fetch(base+'/api/v1/stream/events?topics=device&token='+encodeURIComponent(token),{signal:ac.signal})
  assert.equal(s.status,200)
  assert.match(s.headers.get('content-type'),/^text\/event-stream/)
  let str=''
  for await(const buf of s.body){
   str+=Buffer.from(buf).toString()
   if(/^event:\s*ping\s*$/m.test(str)){console.log(JSON.stringify({http:200,type:'text/event-stream',ping:true}));return}
   assert(str.length<65536)
  }
  throw Error('no heartbeat')
 }finally{
  clearTimeout(timer);ac.abort()
  await fetch(base+'/auth/logout',{method:'POST',headers:{Authorization:'Bearer '+token}})
 }
}
run().catch(()=>{console.error('SSE heartbeat failed');process.exitCode=1})
