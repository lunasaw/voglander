import http.server as web
import json, re, socket, threading, time, urllib.request, urllib.parse, struct, traceback

def changed(stream, state=True):
    media = dict(app="rtp", stream=stream, schema="rtsp", vhost="__defaultVhost__", mediaServerId="qa-media", regist=state, originType=1)
    body = json.dumps(media).encode()
    req = urllib.request.Request("http://127.0.0.1:19091/index/hook/on_stream_changed", headers={"Content-type":"application/json"}, data=body)
    with urllib.request.urlopen(req, timeout=5) as r:
        assert r.status == 200 and json.load(r)['code'] == 0
    print('media', 'online' if state else 'offline', stream)

class Handler(web.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def reply(self, code=200, data=b'', mime='application/json'):
        if isinstance(data,dict): data=json.dumps(data).encode()
        self.send_response(code)
        self.send_header("Content-Type",mime)
        self.send_header("Content-Length",str(len(data)))
        self.end_headers()
        self.wfile.write(data)
    def do_POST(self):
        url=urllib.parse.urlsplit(self.path)
        b=self.rfile.read(int(self.headers.get("Content-Length",0)))
        if self.headers.get("Transfer-Encoding", "").lower()=='chunked':
            while True:
                size=int(self.rfile.readline().split(b';',1)[0].strip(),16)
                if size==0:
                    self.rfile.readline()
                    break
                b+=self.rfile.read(size)
                assert self.rfile.read(2)==b'\r\n'
        if url.path == '/gateway/gb28181/invite/response':
            payload=json.loads(b)
            if payload.get('callId')=='v4gb-invite-1' and payload.get('statusCode')==200 and payload.get('sdp')=='v=0\r\ns=synthetic\r\n':
                print('gateway-received',payload['callId'])
                return self.reply(204)
            return self.reply(422)
        if not url.path.startswith('/index/api/'):return self.reply(404)
        op=url.path.split('/')[-1]
        args=urllib.parse.parse_qs(url.query)
        if b and not b.startswith(b'v=0'):
            if b.startswith(b'{'):args.update({k:[v] for k,v in json.loads(b).items()})
            else:args.update(urllib.parse.parse_qs(b.decode()))
        stream=(args.get('stream_id') or args.get('stream') or args.get('streamId') or [''])[0]
        print('zlm',op,stream if stream.startswith('gb_') else '-',sorted(k for k in args if k!='secret'))
        data=[]
        if op=='openRtpServer':
            if not re.fullmatch('gb_(?:live_[0-9]{20}_[0-9]{20}|back_[a-f0-9]{32})',stream):return self.reply(422)
            threading.Timer(.48,changed,args=(stream,)).start()
        if op=='whep':
            if not stream.startswith('gb_live_') or not b.startswith(b'v=0'):return self.reply(400)
            return self.reply(201,b'v=0\r\ns=synthetic-answer\r\n','application/sdp')
        if op=='getServerConfig': data=[{'general.mediaServerId':'qa-media','http.port':'19192','rtsp.port':'554','rtmp.port':'1935'}]
        if op=='getApiList':data=['/index/api/openRtpServer','/index/api/closeRtpServer']
        if op=='getStreamUrl':data='rtsp://127.0.0.1/rtp/'+stream
        if op=='getMediaList':data=[dict(app="rtp",stream=stream,schema="rtsp",vhost="__defaultVhost__")]
        self.reply(200,dict(code=0,msg='ok',port=21001,online=True,result=True,hit=1,closed=1,exist=True,data=data))
    do_GET=do_POST

def sip():
    s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
    s.bind(('127.0.0.1',19296))
    audio=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
    audio.bind(('127.0.0.1',19298))
    def relay():
        while True:
            p,addr=audio.recvfrom(2048)
            if len(p)==172 and p[1]&127==8:
                print("uplink",len(p))
                audio.sendto(struct.pack('!BBHII',0x80,8,1,160,784)+b'\xd5'*160,addr)
    threading.Thread(target=relay,daemon=True).start()
    while True:
        payload,src=s.recvfrom(65535)
        lines=payload.decode('ascii',errors='ignore').split('\r\n')
        kind=lines[0].split()[0]
        print("sip",kind)
        if kind not in ('INVITE','BYE','MESSAGE','SUBSCRIBE','INFO'):continue
        headers={l.split(':',1)[0].lower():l.split(':',1)[1].strip() for l in lines[1:] if ':' in l}
        h=['SIP/2.0 200 OK']
        for k in ['Via','From','To','Call-ID','CSeq']:
            v=headers[k.lower()]
            if k=='To' and ';tag=' not in v:v+=';tag=v4device'
            h.append(k+': '+v)
        h.append('Contact: <sip:34020000001320000992@127.0.0.1:19296>')
        body=''
        if kind=='INVITE':
            body='v=0\r\no=34020000001320000992 0 0 IN IP4 127.0.0.1\r\ns=Talk\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio 19298 RTP/AVP 8\r\na=rtpmap:8 PCMA/8000\r\na=sendrecv\r\n'
            h.append('Content-Type: application/sdp')
        h.append('Content-Length: '+str(len(body)))
        s.sendto(('\r\n'.join(h)+'\r\n\r\n'+body).encode(),src)

threading.Thread(target=sip,daemon=True).start()
web.ThreadingHTTPServer(('127.0.0.1',19192),Handler).serve_forever()
