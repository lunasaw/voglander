const assert=require('node:assert/strict')
async function main(){
 const base='http://127.0.0.1:19091'
 let token
 async function call(path,method='GET',data,expected=0) {
   const res=await fetch(base+path,{method,headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},body: data ? JSON.stringify(data):undefined,signal:AbortSignal.timeout(15000)})
   const r=await res.json()
   if(res.status!==200||r.code!==expected)throw new Error(path+' HTTP '+res.status+' code '+r.code)
   return r.data
 }
 token=(await call('/auth/login','POST',{username:'admin',password:process.env.QA_PASSWORD})).accessToken
 assert(token)
 try{
  const cfg=await call('/api/v1/lab/client/config')
  const id=cfg.clientId
  assert.equal(id,'34020000001320000011')
  const devs=await call('/api/v1/device/list?deviceId='+id)
  const channels=await call('/api/v1/deviceChannel/getPage','POST',{deviceId:id})
  if(!devs.length && !channels.total){
    console.log(JSON.stringify({labDeviceAbsent:true,channelCount:0,readBackEmpty:true}));return
  }
  assert.equal(devs.length,1);assert.equal(devs[0].deviceId,id)
  // Registration may publish the four default channels before the explicit single-channel push.
  assert([1,4].includes(channels.total),'Unexpected lab catalogue size')
  assert.equal(channels.items.length,channels.total)
  assert.equal(new Set(channels.items.map(c=>c.id)).size,channels.total)
  assert(Number(devs[0].id)>0)
  for(const ch of channels.items){
   assert.equal(ch.deviceId,id)
   assert(Number(ch.id)>0)
   await call('/api/v1/deviceChannel/deleteOne','DELETE',{id:ch.id})
   await call('/api/v1/deviceChannel/get/'+ch.id,'GET',undefined,500)
  }
  assert.equal((await call('/api/v1/deviceChannel/getPage','POST',{deviceId:id})).total,0)
  assert.equal(await call('/api/v1/device/delete/'+devs[0].id,'DELETE'),true)
  assert.equal((await call('/api/v1/device/list?deviceId='+id)).length,0)
  console.log(JSON.stringify({labDeviceRemoved:true,channelCount:channels.total,readBackEmpty:true}))
 }finally{await call('/auth/logout','POST')}
}
main().catch(e=>{console.error(e.message);process.exitCode=1})
