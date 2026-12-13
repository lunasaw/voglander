const fs=require('node:fs')
const raw=JSON.parse(fs.readFileSync(process.argv[2]||'scenarios.json'))
function item({method,path,label,pre,headers=[],status,body,multipart,code,msg,script}) {
  const request={method,url:'http://127.0.0.1:19091'+path,header:headers.map(({name,value})=>({key:name,value}))}
  if (multipart) request.body={mode:'formdata',formdata:multipart.map(({name,type,value})=>{
    if (type==='file'){
      if(value!=='vgl-synthetic.jpg')throw Error('Unexpected upload source')
      return {key:name,type,src:value}
    }
    return {key:name,type,value}
  })}
  if(body){request.header.push({key:'Content-Type',value:'application/json'});request.body={mode:'raw',raw:body}}
  if(!script || !script.includes('pm.test('))throw Error('Missing data assertion: '+label)
  const validation='pm.test("HTTP '+status+'",function(){pm.response.to.have.status('+status+');});'+
    (code!=null?'pm.test("业务码 '+code+'",function(){pm.expect(pm.response.json().code).to.eql('+code+');});':'')+
    (msg?'pm.test("响应消息",function(){pm.expect(pm.response.json().msg).to.eql('+JSON.stringify(msg)+');});':'')+script
  const event=[...(pre?[{listen:'prerequest',script:{exec:[pre]}}]:[]),{listen:'test',script:{exec:[validation]}}]
  return {name:label+' '+method+' '+path,request,event}
}
const out={info:{name:'VGL 业务场景',schema:'https://schema.getpostman.com/json/collection/v2.1.0/collection.json'},item:Object.entries(raw.groups).map(([name,ss])=>({name,item:ss.map(item)}))}
fs.writeFileSync(process.argv[3]||'collection.json',JSON.stringify(out))
