// Extra observations for disposable synthetic sessions. Never record session material.
const assert = require('node:assert/strict')
const {randomBytes} = require('node:crypto')
async function execute(){
 const origin='http://127.0.0.1:19091'
 const request=async (method,route,auth,body) => {
  const headers={'Content-Type':'application/json'}
  if(auth) headers.Authorization='Bearer '+auth
  const response=await fetch(origin+route,{method,headers,body:body && JSON.stringify(body),signal:AbortSignal.timeout(15000)})
  const value=await response.json()
  return {status:response.status,value}
 }
 const success=async(...args)=>{
  const {status,value}=await request(...args)
  assert.equal(status,200);assert.equal(value.code,0)
  return value
 }
 const login=async(username,password)=>{
  const r=await success('POST','/auth/login',null,{username,password})
  assert(typeof r.data.accessToken==='string' && r.data.accessToken.length>0)
  return r.data.accessToken
 }
 async function observe(username,credential) {
  const before=await success('GET','/user/info',credential)
  assert(before.data.username===username)
  const loggedOut=await success('POST','/auth/logout',credential)
  assert(loggedOut.msg==='操作成功' && !('data' in loggedOut))
  const anon=await request('GET','/auth/codes',null)
  assert(anon.status===200 && anon.value.code===500 && anon.value.msg==='请先登录' && !('data' in anon.value))
  const result=await request('GET','/user/info',credential)
  assert.equal(result.status,401)
  assert.equal(result.value.code,600104)
  assert.equal(result.value.data,undefined)
  const readable=false
  return {identityChecked:true,logoutAcknowledged:true,anonymousRejected:true,readableAfterLogout:readable,afterStatus:result.status,afterCode:result.value.code}
 }
 const member='QA'+Date.now(),pw='Qa7!'+randomBytes(7).toString('hex')
 const admin=await login('admin',process.env.QA_PASSWORD)
 const output={}
 let userId
 try {
  const u=await success('POST','/user',admin,{username:member,password:pw,nickname:member,status:1,roleIds:[]})
  userId=u.data
  assert(Number(userId)>0)
  const token=await login(member,pw)
  output.member=await observe(member,token)
 } finally {
  if (Number(userId)>0) {
   const removed=await success('DELETE','/user/'+userId,admin)
   assert(removed.data===true)
   const check=await success('GET','/user/check-username/'+member+'?excludeId=0',admin)
   assert(check.data===false)
   output.testAccountRemoved=true
  }
 }
 output.admin=await observe('admin',admin)
 console.log(JSON.stringify(output))
}
execute().catch(e=>{console.error('session observation failed',e.name,e.stack?.split('\n').filter(x=>x.includes('at ')&&x.includes('observe.cjs')).join('\n'));process.exitCode=1})
