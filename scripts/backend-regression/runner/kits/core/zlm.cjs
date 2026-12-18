const http=require('node:http')
const allowed=new Set('addFFmpegSource addProbe addStreamProxy addStreamPusherProxy addWebrtcRoomKeeper broadcastMessage closeRtpServer close_stream close_streams connectRtpServer delFFmpegSource delStreamProxy delStreamPusherProxy delWebrtcRoomKeeper deleteRecordDirectory deleteSnapDirectory delete_webrtc downloadBin downloadFile getAllSession getApiList getMP4RecordFile getMediaInfo getMediaList getMediaPlayerList getMp4RecordSummary getProxyInfo getProxyPusherInfo getRtpInfo getServerConfig getSnap getStatistic getStorageSpace getStreamUrl getThreadsLoad getWebrtcProxyPlayerInfo getWorkThreadsLoad isMediaOnline isRecording kick_session kick_sessions listFFmpegSource listRtpSender listRtpServer listStreamProxy listStreamPusherProxy listWebrtcRoomKeepers listWebrtcRooms loadMP4File login logout openRtpServer openRtpServerMultiplex pauseRtpCheck pauseStream restartServer resumeRtpCheck searchOnvifDevice seekRecordStamp seekStream setRecordSpeed setServerConfig setStreamSpeed stack/reset stack/start stack/stop startMultiMp4Publish startRecord startRecordTask startSendRtp startSendRtpPassive startSendRtpTalk stopMultiMp4Publish stopRecord stopSendRtp updateRtpServerSSRC version webrtc whep whip'.split(' '))
const media={app:'live',stream:'qa',schema:'rtsp',vhost:'__defaultVhost__'}
const fixtures={
 getApiList:['/index/api/listRtpServer','/private','/index/api/listRtpServer','/index/api/listRtpSender'],
 listRtpServer:[{stream_id:'qa',port:21001},{stream_id:'qa2',port:21002}],
 getServerConfig:[{'general.mediaServerId':'qa','http.port':'19192','rtsp.port':'554','rtmp.port':'1935'}],
 getMediaList:[media],getMediaInfo:media,getMediaPlayerList:{},getStatistic:{},version:{branchName:'qa',commitHash:'abc123',buildTime:'2026-01-01',branch_name:'qa',commit_hash:'abc123',build_time:'2026-01-01'},
 getAllSession:[],getThreadsLoad:[{load:1,delay:1}],getWorkThreadsLoad:[{load:1,delay:1}],getMP4RecordFile:{paths:['qa.mp4']},
 listRtpSender:['qa'],searchOnvifDevice:['127.0.0.1'],getStreamUrl:'rtsp://127.0.0.1/live/qa',
 listWebrtcRoomKeepers:['qa'],listWebrtcRooms:['qa'],getProxyInfo:{key:'qa'},getProxyPusherInfo:{key:'qa'}
}
for(const name of ['StreamProxy','StreamPusherProxy','FFmpegSource']){
 fixtures['add'+name]={key:'qa'};fixtures['del'+name]={flag:true}; fixtures['list'+name]=[{key:'qa'}]
}
const proxies = new Map()
http.createServer(async(req,res)=>{
 const path=req.url.split('?')[0],op=path.slice('/index/api/'.length)
 console.log(req.method,path)
 let raw=''
 for await (const chunk of req) raw+=chunk
 if (op==='addStreamProxy') proxies.set(fixtures.addStreamProxy.key,fixtures.addStreamProxy)
 if (op==='delStreamProxy') {
  const args=new URL(req.url,'http://127.0.0.1').searchParams
  const key=args.get('key') ?? (raw.startsWith('{') ? JSON.parse(raw).key : new URLSearchParams(raw).get('key'))
  fixtures.delStreamProxy.flag=proxies.delete(key)
 }
 if (op==='listStreamProxy') fixtures.listStreamProxy=[...proxies.values()]
 if(!path.startsWith('/index/api/') || !allowed.has(op)){res.writeHead(404);res.end('{"code":-1}');return}
 if(op==='getSnap'){res.writeHead(200,{'Content-Type':'image/jpeg'});res.end(Buffer.from('ffd8ffe000104a46494600010100000100010000ffd9','hex'));return}
 if(['whip','whep','webrtc'].includes(op)){res.writeHead(200,{'Content-Type':'application/sdp'});res.end('v=0\r\ns=qa\r\n');return}
 res.setHeader('Content-Type','application/json')
 res.end(JSON.stringify({code:0,msg:'qa',data:fixtures[op]??'qa',port:21001,local_port:21002,result:true,online:true,hit:1,closed:1,exist:true}))
}).listen(19192,'127.0.0.1')
