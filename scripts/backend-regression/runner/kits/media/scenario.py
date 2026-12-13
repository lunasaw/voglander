import json
from pathlib import Path
groups={}
def js(x):return json.dumps(x,ensure_ascii=False,separators=(',',':'))
auth=[dict(name='Authorization',value='Bearer {{qaToken}}',enable=True)]
nh=[dict(name='X-Node-Key',value='qa-media',enable=True)]
def req(label,path,expect,body=None,method=None,code=0,headers=auth,status=200,raw=False):
 p=path if path.startswith('/')else'/api/v1/'+path
 scr='pm.test('+js(label)+',function(){const e=pm.expect,v=k=>pm.variables.get(k);'+(''if raw else 'const j=pm.response.json(),d=j.data;')+expect+'});'
 s=dict(label=label,path=p,method=method or ('GET' if body is None else 'POST'),status=status,script=scr)
 if code is not None:s['code']=code
 if headers:s['headers']=headers
 if body is not None:s['body']=js(body)
 seq.append(s)
def ident(k):return 'e(d).to.be.a("number").and.above(0);pm.variables.set("'+k+'",String(d));'
def start(name):
 global seq
 seq=[];groups[name]=seq
 req('管理员登录','/auth/login','e(d.accessToken).to.be.a("string").and.not.empty;pm.variables.set("qaToken",d.accessToken);',dict(username='admin',password='{{qaPassword}}'),headers=[])
 req('登记合成节点','mediaNode/insert',ident('medNode'),dict(name='Media QA',serverId='qa-media',host='http://127.0.0.1:19192',secret='synthetic',enabled=True,hookEnabled=True,weight=1))
 req('节点上线','mediaNode/updateStatus/qa-media?status=1','e(j.msg).to.eql("状态更新成功");',method='PUT')
 req('回读在线状态','mediaNode/getByServerId/qa-media','e(d).to.include({id:Number(v("medNode")),enabled:true,status:1,serverId:"qa-media"});')
def end():
 req('删除临时节点','mediaNode/deleteByServerId/qa-media','e(j.msg).to.eql("删除成功");',method='DELETE')
 req('确认节点已删除','mediaNode/getByServerId/qa-media','e(j.msg).to.eql("节点不存在");e(j).not.to.have.property("data");',code=500)
 req('退出并清除临时令牌','/auth/logout','e(j).to.eql({msg:"操作成功",code:0});pm.variables.unset("qaToken");',method='POST')
 req('退出后无法再读取权限','/auth/codes','e(j.msg).to.eql("请先登录");e(j).not.to.have.property("data");',headers=[],code=500)
def purge(p,push=False):
 req('业务删除目标代理',p+('deletePushProxy' if push else 'deleteStreamProxy'),'e(d).to.eql(true);',dict(id='{{medProxy}}'),'DELETE')
 req('回读代理已不存在',p+'get/{{medProxy}}','e(j.msg).to.eql("'+('推流' if push else '')+'代理不存在");e(j).not.to.have.property("data");',code=500)
 req('核验代理列表无残留',p+'getPage','e(d.items).to.eql([]);e(d.total).to.eql(0);',dict(app='live'))
start('拉流业务增改与四种回放控制')
p='proxy/'
url='rtsp://127.0.0.1:19554/live/qa'
data=dict(app='live',stream='qa',url=url,serverId='qa-media',description='origin',status=0)
req('创建停用的拉流代理',p+'createStreamProxy',ident('medProxy'),data)
req('回读拉流来源及初始状态',p+'get/{{medProxy}}','e(d).to.include({id:Number(v("medProxy")),stream:"qa",status:0,url:"'+url+'",description:"origin"});')
req('停用时不允许控制','proxy-playback/{{medProxy}}','e(d.actions).to.eql([]);e(d.reason).to.eql("SOURCE_UNAVAILABLE");')
req('启用拉流并修改说明',p+'updateStreamProxy','e(d).to.eql(true);',dict(data,id='{{medProxy}}',status=1,description='edited'),'PUT')
req('回读拉流更新状态',p+'get/{{medProxy}}','e(d).to.include({status:1,serverId:"qa-media",description:"edited"});')
req('外部媒体节点登记拉流','/zlm/api/proxy/add','e(d.key).to.eql("__defaultVhost__/live/qa");',dict(app='live',stream='qa',url=url,vhost='__defaultVhost__',timeoutSec=1),headers=nh)
req('回调绑定同一代理',p+'get/{{medProxy}}','e(d).to.include({id:Number(v("medProxy")),onlineStatus:1,proxyKey:"__defaultVhost__/live/qa",serverId:"qa-media"});')
req('查询媒体节点可用控制','proxy-playback/{{medProxy}}','e(d.actions).to.have.members(["PAUSE","RESUME","SEEK","SPEED"]);')
for act,opt in [('PAUSE',{}),('RESUME',{}),('SEEK',dict(positionSeconds=45)),('SPEED',dict(speed=2))]:
 req('下发 '+act,'proxy-playback/{{medProxy}}','e(d).to.eql(true);',dict(action=act,**opt))
purge(p);end()
for specific in [False,True]:
 start('指定媒体节点推流启停' if specific else '推流业务增改与删除')
 p='push-proxy/'
 data=dict(app='live',stream='out',dstUrl='rtmp://127.0.0.1:19359/live/out',serverId='qa-media',schema='rtsp',description='origin',status=1 if specific else 0)
 req('创建指定节点推流' if specific else '创建推流代理',p+('createPushProxyWithNode' if specific else 'createPushProxy'),ident('medProxy'),data)
 req('核验推流目标、编号与状态',p+'get/{{medProxy}}','e(d.id).to.eql(Number(v("medProxy")));e(d).to.include('+js(data)+');'+('e(d).to.include({onlineStatus:1,proxyKey:"push-synthetic"});'if specific else ''))
 if specific:
  req("通知节点停止推流",p+"stop/{{medProxy}}","e(d).to.eql(true);",method="POST")
  req("确认目标推流已离线",p+"get/{{medProxy}}",'e(d).to.include({id:Number(v("medProxy")),onlineStatus:0,stream:"out"});')
 req('修改推流并设为停用',p+'updatePushProxy','e(d).to.eql(true);',dict(data,id='{{medProxy}}',description='changed',status=0),'PUT')
 req('回读更新后的说明与状态',p+'get/{{medProxy}}','e(d).to.include({id:Number(v("medProxy")),serverId:"qa-media",description:"changed",status:0,stream:"out"});')
 purge(p,True);end()
start('本机媒体预览与协商内容')
q='?node=qa-media&vhost=__defaultVhost__&app=live&stream=qa'
req('校验 FLV 标记、版本及禁止缓存','media-preview/flv'+q,'e(pm.response.headers.get("Content-Type")).to.include("video/x-flv");e(pm.response.headers.get("Cache-Control")).to.include("no-store");e(pm.response.headers.get("X-Content-Type-Options")).to.eql("nosniff");e(pm.response.text().slice(0,4)).to.eql("FLV\\x01");e(pm.response.text().length).to.eql(13);',code=None,raw=True)
req('SDP 应答与发出的提议不同','media-preview/webrtc'+q,'e(d).to.eql("v=0\\r\\ns=qa-answer\\r\\n");',dict(sdp='v=0\r\ns=qa-offer\r\n'))
end()
start('区域标签修订、调度预演与恢复')
dev='34020000001320000444'
req('创建路由用设备','device/insert',ident('medDevice'),dict(deviceId=dev,name='QA Preview',type=1,protocol=1,subType=1,ip='192.0.2.17',port=5060,serverIp='127.0.0.1'))
m='media-orchestration/'
stock={'shanghai':dict(name='上海',active=True),'beijing':dict(name='北京',active=True)}
tags={**stock,'shanghai':dict(name='测试区域',active=True)}
empty=dict(nodes={},deviceRegions={},fallbacks={},dispatchEnabled=False)
policy=dict(nodes={'qa-media':dict(region='shanghai',capacity=5,draining=False,operations=['GB_RECEIVE'])},deviceRegions={dev:'shanghai'},fallbacks={},dispatchEnabled=False)
def assertpolicy(n,data,t):return 'e(d).to.eql('+js(dict(data,revision=n,regionTags=t))+');'
req('回读出厂策略',m+'topology',assertpolicy(0,empty,stock))
req('修改标签并递增版本',m+'region-tags',assertpolicy(1,empty,tags),dict(revision=0,regionTags=tags),'PUT')
req('旧版本写入被拒绝',m+'region-tags','e(j.msg).to.include("已变更");e(j).not.to.have.property("data");',dict(revision=0,regionTags=stock),'PUT',409)
req('版本冲突不覆盖标签',m+'topology',assertpolicy(1,empty,tags))
req('保存设备与节点策略',m+'topology',assertpolicy(2,policy,tags),dict(policy,revision=1,regionTags=tags),'PUT')
req('回查保存后的策略',m+'topology',assertpolicy(2,policy,tags))
req('验证本区节点被选中',m+'plan?deviceId='+dev,'e(d).to.include({deviceId:"'+dev+'",homeRegion:"shanghai",readOnly:true});e(d.required).to.eql(["GB_RECEIVE"]);e(d.decision).to.include({nodeId:"qa-media",region:"shanghai",reason:"LOCAL"});e(d.candidates[0]).to.include({id:"qa-media",capacity:5,active:0,health:"READY"});')
req('预演不实际分配',m+'allocations','e(d).to.eql([]);')
req('清空设备与节点绑定',m+'topology',assertpolicy(3,empty,tags),dict(empty,revision=2,regionTags=tags),'PUT')
req('恢复区域标签',m+'region-tags',assertpolicy(4,empty,stock),dict(revision=3,regionTags=stock),'PUT')
req('核对策略与初始内容一致',m+'topology',assertpolicy(4,empty,stock))
req('保留四次成功写入的审计',m+'audit','e(d.map(x=>x.revision)).to.eql([4,3,2,1]);')
req('删除合成设备','device/delete/{{medDevice}}','e(d).to.eql(true);',method='DELETE')
req('原设备不再可见','device/list?deviceId='+dev,'e(d).to.eql([]);')
end()
Path('scenarios.json').write_text(json.dumps(dict(version='4.0-media',groups=groups),ensure_ascii=False,indent=2))
