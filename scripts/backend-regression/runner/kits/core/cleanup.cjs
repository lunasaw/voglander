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
  // V21 protects registered assets. Check the very same GB request after removing
  // its temporary registration so a name-based rejection cannot satisfy the suite.
  const asset=JSON.parse(require('node:fs').readFileSync('/runtime/asset-case','utf8'))
  assert.match(asset.deviceId,/^onvif-qa-[0-9]{13}$/)
  const assets='/api/v1/device/'
  const created=await call(assets+'insert','POST',asset)
  assert(Number(created)>0)
  assert.equal((await call(assets+'get/'+created)).deviceId,asset.deviceId)
  assert.equal(await call(assets+'delete/'+created,'DELETE'),true)
  assert.equal((await call(assets+'list?deviceId='+asset.deviceId)).length,0)
  const cfg=await call('/api/v1/lab/client/config')
  const id=cfg.clientId
  assert.equal(id,'34020000001320000011')
  const devs=await call('/api/v1/device/list?deviceId='+id)
  const channels=await call('/api/v1/deviceChannel/getPage','POST',{deviceId:id})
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
  const app='qa-batch-'+Date.now(),p='/api/v1/proxy/'
  // The SDK deletes the remote stream. Its add hook also wrote a distinct local proxy record.
  const hook=await call(p+'get','POST',{app:'live',stream:'qa'})
  assert.equal(hook.app,'live');assert.equal(hook.stream,'qa')
  assert.equal(hook.url,'rtsp://127.0.0.1/live/qa')
  assert.equal(hook.proxyKey,'qa')
  assert(Number(hook.id)>0)
  // The SDK hook stores the remote key. The collection has already removed its
  // temporary node, so restore access to the same isolated peer before deletion.
  const serverId='qa-cleanup-'+Date.now()
  const node=await call('/api/v1/mediaNode/insert','POST',{name:'QA cleanup',serverId,
   host:'http://127.0.0.1:19192',secret:require('node:crypto').randomBytes(20).toString('hex'),
   enabled:true,hookEnabled:false,weight:100})
  assert(Number(node)>0)
  assert.equal(await call(p+'update','PUT',{id:hook.id,serverId}),hook.id)
  const rebound=await call(p+'get/'+hook.id)
  assert.equal(rebound.serverId,serverId)
  assert.equal(rebound.proxyKey,hook.proxyKey)
  await call(p+'deleteOne','DELETE',{id:hook.id})
  await call(p+'get/'+hook.id,'GET',undefined,500)
  await call('/api/v1/mediaNode/deleteByServerId/'+serverId,'DELETE')
  await call('/api/v1/mediaNode/getByServerId/'+serverId,'GET',undefined,500)
  const add=async tag=>call(p+'add','POST',{app,stream:'qa-'+tag,status:0,serverId:'qa-missing',url:'rtsp://127.0.0.1:19998/qa/'+tag,streamProxyExtendReq:{schema:'rtsp',vhost:'__defaultVhost__',enableRtsp:tag==='a'}})
  const a=await add('a'), b=await add('b')
  assert(a>0 && b>0 && a!==b)
  const read=x=>call(p+'get/'+x)
  const first=await read(a), second=await read(b)
  assert(first.extend && second.extend && first.extend!==second.extend)
  await call(p+'deleteBatch','DELETE',{app,extend:first.extend,streamProxyExtendReq:{schema:'rtsp'}},500)
  await call(p+'deleteBatch','DELETE',{app,unknownCondition:true},500)
  assert.equal((await read(a)).stream,'qa-a')
  assert.equal((await read(b)).stream,'qa-b')
  await call(p+'deleteBatch','DELETE',{app,extend:first.extend})
  await call(p+'get/'+a,'GET',undefined,500)
  assert.equal((await read(b)).stream,'qa-b')
  await call(p+'deleteOne','DELETE',{id:b})
  await call(p+'get/'+b,'GET',undefined,500)
  console.log(JSON.stringify({sdkHookRemoved:true,labDeviceRemoved:true,labChannelRemoved:true,labChannelCount:channels.total,readBackEmpty:true,rejectedUnsafeFilters:true,batchExactMatch:true,otherProxyPreserved:true,allTestProxiesRemoved:true}))
 }finally{await call('/auth/logout','POST')}
}
main().catch(e=>{console.error(e.message);process.exitCode=1})
