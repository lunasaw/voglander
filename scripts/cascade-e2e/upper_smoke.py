"""Three-process loopback GB28181 platform cascade wire verification."""
import hashlib
import json
import os
import queue
import re
import socket
import sqlite3
import threading
import time
import uuid
import urllib.request
from urllib.error import HTTPError
from xml.etree import ElementTree as ET

PARENT='34020000002000000099'
CHILD='34020000002000000098'
CAM='34020000001320000091'
CHANNEL='34020000001320000092'
MAPPED='34020000001320000093'
ADDR=('127.0.0.1', 25060)
PRODUCT=('127.0.0.1', 5061)
PASSWORD=os.environ['CASCADE_TEST_PASSWORD']
REALM='34020000'
EXPECTED_AUTH_ACCOUNT=os.environ.get('CASCADE_AUTH_ACCOUNT',CHILD)
NONCE=uuid.uuid4().hex
root='http://127.0.0.1:18181'
token=None
events=queue.Queue()
s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
s.bind(ADDR)
s.settimeout(0.3)

def emit(kind, **fields):
    print(json.dumps(dict(kind=kind, **fields),ensure_ascii=False),flush=True)

def uid():
    return uuid.uuid4().hex

def sip_decode(data):
    header, _, body=data.partition(b'\r\n\r\n')
    start,*rows=header.decode('ascii','replace').split('\r\n')
    fields=dict((k.lower(),v.strip()) for k,_,v in (row.partition(':') for row in rows) if k)
    return start,fields,body

def encode(start,headers,body=b''):
    return ('\r\n'.join([start,*[f'{k}: {v}' for k,v in headers],f'Content-Length: {len(body)}','',''])).encode('ascii')+body

def response(start,h,status,extra=()):
    label={200:'OK',401:'Unauthorized',403:'Forbidden',501:'Not Implemented'}[status]
    dst=h['to']
    if ';tag=' not in dst:
        dst+=';tag='+uid()[:10]
    return encode(f'SIP/2.0 {status} {label}', [('Via',h['via']),('From',h['from']),('To',dst),('Call-ID',h['call-id']),('CSeq',h['cseq']),*extra])

def md5(text):
    return hashlib.md5(text.encode()).hexdigest()

def check_digest(h):
    p={k.lower():v.strip('"') for k,v in re.findall(r'([\w-]+)=("[^"]*"|[^,\s]+)',h.get('authorization',''))}
    if not p or p.get('nonce')!=NONCE or p.get('realm')!=REALM or p.get('username')!=EXPECTED_AUTH_ACCOUNT:
        emit('digest_identity',nonce_matches=p.get('nonce')==NONCE,realm_matches=p.get('realm')==REALM,username_matches=p.get('username')==EXPECTED_AUTH_ACCOUNT,username=p.get('username'),algorithm=p.get('algorithm'))
        return False
    a1=md5(f'{EXPECTED_AUTH_ACCOUNT}:{REALM}:{PASSWORD}')
    a2=md5('REGISTER:'+p['uri'])
    suffix=(p['nc']+':'+p['cnonce']+':'+p['qop']+':') if p.get('qop') else ''
    valid=p.get('response')==md5(a1+':'+NONCE+':'+suffix+a2)
    if not valid:
        emit('digest_comparison',uri=p.get('uri'),qop=p.get('qop'),algorithm=p.get('algorithm'),response_present=bool(p.get('response')))
    return valid

def recv_loop():
    while True:
        try:
            data,peer=s.recvfrom(65535)
        except socket.timeout:
            continue
        start,h,b=sip_decode(data)
        doc=None
        if b:
            try: doc=ET.fromstring(b)
            except ET.ParseError: pass
        if start.startswith('REGISTER '):
            valid=check_digest(h)
            unregister=(h.get('expires')=='0' or 'expires=0' in h.get('contact',''))
            if valid:
                answer=response(start,h,200,[('Contact',h['contact'])] if h.get('contact') else [])
                emit('unregister' if unregister else 'register',authenticated=True)
                events.put(('unregister' if unregister else 'register',h,doc))
            elif not re.search(r'(?:^|[, ])response=',h.get('authorization',''),re.I):
                answer=response(start,h,401,[('WWW-Authenticate',f'Digest realm="{REALM}", nonce="{NONCE}", algorithm=MD5')])
                emit('digest_challenge',unregister=unregister)
            else:
                answer=response(start,h,403)
                emit('bad_digest')
            s.sendto(answer,peer)
        elif start.startswith(('MESSAGE ','NOTIFY ')):
            s.sendto(response(start,h,200),peer)
            cmd=doc.findtext('CmdType') if doc is not None else None
            sn=doc.findtext('SN') if doc is not None else None
            emit('uplink',method=start.split()[0],xml_type=doc.tag if doc is not None else None,cmd=cmd,sn=sn)
            events.put((cmd,h,doc))
        elif start.startswith('SIP/'):
            events.put(('status',h,start))
        else:
            emit('other_wire',method=start.split()[0])

def api(path,method='GET',payload=None):
    headers={'Content-Type':'application/json'}
    if token: headers['Authorization']='Bearer '+token
    req=urllib.request.Request(root+path,headers=headers,method=method,data=json.dumps(payload).encode() if payload is not None else (b'' if method=='POST' else None))
    try:
        with urllib.request.urlopen(req,timeout=4) as rsp: d=json.load(rsp)
    except HTTPError as err: raise RuntimeError(f'{method} {path} HTTP {err.code}') from err
    if d.get('code')!=0: raise RuntimeError(f'{method} {path}: {d.get("msg")}')
    return d.get('data')

def wait_event(fn,secs=5):
    limit=time.monotonic()+secs
    while (remain:=limit-time.monotonic())>0:
        try: e=events.get(timeout=remain)
        except queue.Empty: break
        if fn(e): return e
    return None

def query(cmd,target,sn,extra=''):
    xml=f'<?xml version="1.0" encoding="UTF-8"?><Query><CmdType>{cmd}</CmdType><SN>{sn}</SN><DeviceID>{target}</DeviceID>{extra}</Query>'.encode()
    callid=uid()
    recipient=os.environ.get('CASCADE_QUERY_SIP_TO') or target
    h=[('Via',f'SIP/2.0/UDP 127.0.0.1:{ADDR[1]};rport;branch=z9hG4bK{uid()}'),('From',f'<sip:{PARENT}@127.0.0.1:{ADDR[1]}>;tag={uid()[:12]}'),('To',f'<sip:{recipient}@127.0.0.1:{PRODUCT[1]}>'),('Call-ID',callid),('CSeq','1 MESSAGE'),('Max-Forwards','70'),('Content-Type','Application/MANSCDP+xml')]
    s.sendto(encode(f'MESSAGE sip:{recipient}@127.0.0.1:{PRODUCT[1]} SIP/2.0',h,xml),PRODUCT)
    got=None
    status=None
    limit=time.monotonic()+5
    while (remaining:=limit-time.monotonic())>0:
        try: k,h,doc=events.get(timeout=remaining)
        except queue.Empty: break
        if k=='status' and h.get('call-id')==callid: status=doc.split()[1]
        if k==cmd and doc is not None and doc.tag=='Response' and doc.findtext('SN')==str(sn): got=doc
        if got is not None and status is not None: break
    return status,got

def run():
    global token
    threading.Thread(target=recv_loop,daemon=True).start()
    token=api('/auth/login','POST',{'username':'admin','password':os.environ.get('LAB_PASSWORD','admin123')})['accessToken']
    base='/api/v1/cascade/platform'
    platform=api(base,'POST',dict(platformId=PARENT,platformIp='127.0.0.1',platformDomain='127.0.0.1',platformPort=ADDR[1],username=CHILD,password=PASSWORD,localClientId=CHILD,localIp='127.0.0.1',localPort=PRODUCT[1],keepaliveInterval=4,registerExpires=60,transport='UDP',charset='UTF-8'))
    api(f'{base}/{platform}/enable','POST')
    reg=wait_event(lambda e:e[0]=='register',15)
    emit('verdict',case='REGISTER/Digest',result='pass' if reg else 'fail',account=EXPECTED_AUTH_ACCOUNT)
    if not reg: return
    heartbeat=wait_event(lambda e:e[0]=='Keepalive',12)
    emit('verdict',case='Keepalive',result='pass' if heartbeat else 'fail')
    with sqlite3.connect(os.environ['VOG_DB']) as db:
        deadline=time.monotonic()+12
        while time.monotonic()<deadline:
            c=db.execute("SELECT count(*) FROM tb_device_channel WHERE channel_id=?",(CHANNEL,)).fetchone()
            if c[0]: break
            time.sleep(.25)
        else: raise RuntimeError('independent camera Catalog not persisted')
    api('/api/v1/cascade/channel','POST',dict(platformId=PARENT,localDeviceId=CAM,localChannelId=CHANNEL,cascadeChannelId=MAPPED,cascadeName='Cascade fixture IPC'))
    for sn,(cmd,target,extra) in enumerate([
        ('Catalog',CHILD,''),('DeviceInfo',CHILD,''),('DeviceStatus',CHILD,''),
        ('ConfigDownload',CHILD,'<ConfigType>BasicParam</ConfigType>'),
        ('PresetQuery',MAPPED,''),('MobilePosition',MAPPED,''),
        ('RecordInfo',MAPPED,'<StartTime>2026-12-05T10:00:00</StartTime><EndTime>2026-12-05T10:30:00</EndTime><Type>all</Type>')
    ],101):
        status,doc=query(cmd,target,sn,extra)
        got_id=doc.findtext('DeviceID') if doc is not None else None
        result=doc.findtext('Result') if doc is not None else None
        mapped=any(n.text==MAPPED for n in doc.findall('DeviceList/Item/DeviceID')) if doc is not None else False
        ok=status=='200' and doc is not None and (cmd!='Catalog' or mapped) and result!='ERROR'
        detail={}
        if doc is not None and cmd=='RecordInfo':
            segments=doc.findall('RecordList/Item')
            detail=dict(count=len(segments), declared=doc.findtext('SumNum'),
                         names=[x.findtext('Name') for x in segments],
                         exposedItemIds=[x.findtext('DeviceID') for x in segments])
            ok=ok and got_id==MAPPED and detail['count']==1 and detail['names']==['Cascade fixture segment']
        emit('verdict',case=cmd,result='response-observed' if ok else 'fail',sip=status,device=got_id,xml_result=result,mapped=mapped,**detail)
    api(f'{base}/{platform}/disable','POST')
    bye=wait_event(lambda e:e[0]=='unregister',7)
    emit('verdict',case='REGISTER Expires=0',result='pass' if bye else 'fail')

if __name__=='__main__':
    run()
