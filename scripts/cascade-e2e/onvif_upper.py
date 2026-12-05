"""Independent upper platform: prove ONVIF -> RTP/PS -> actual video decode."""
import os
import pathlib
import socket
import struct
import subprocess
import threading
import time
from urllib.request import urlopen

import upper_smoke as u

ALIAS='34020000001320000094'
PORT=25062
SSRC=123456789

def main():
    threading.Thread(target=u.recv_loop, daemon=True).start()
    u.token=u.api('/auth/login','POST',{'username':'admin','password':os.environ.get('LAB_PASSWORD','admin123')})['accessToken']
    u.api('/api/v1/mediaNode/insert','POST',{'serverId':'zlm-lab','name':'Cascade media','host':'http://127.0.0.1:18082','secret':'voglander-local-lab','enabled':True,'hookEnabled':True,'weight':1})
    camera=u.api('/api/v1/onvif/devices','POST',dict(name='Independent ONVIF camera',node='zlm-lab',address='http://127.0.0.1:38093/onvif/device_service'))
    device='onvif-'+camera['id']
    base='/api/v1/cascade/platform'
    platform=u.api(base,'POST',dict(platformId=u.PARENT,platformIp='127.0.0.1',platformDomain='127.0.0.1',platformPort=u.ADDR[1],username=u.CHILD,password=u.PASSWORD,localClientId=u.CHILD,localIp='127.0.0.1',localPort=u.PRODUCT[1],keepaliveInterval=4,registerExpires=120,transport='UDP',charset='UTF-8'))
    u.api('/api/v1/cascade/channel','POST',dict(platformId=u.PARENT,localDeviceId=device,localChannelId=device,cascadeChannelId=ALIAS,cascadeName='ONVIF export'))
    u.api(f'{base}/{platform}/enable','POST')
    assert u.wait_event(lambda e:e[0]=='register',15), 'Cascade registration'
    assert u.wait_event(lambda e:e[0]=='Keepalive',10), 'Cascade online'
    status, doc=u.query('Catalog',u.CHILD,201)
    assert status=='200' and doc is not None
    items=[x.text for x in doc.findall('DeviceList/Item/DeviceID')]
    assert items==[ALIAS], items
    u.emit('onvif_catalog',mapped=True,count=len(items))
    media=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
    media.bind(('127.0.0.1',PORT))
    media.settimeout(0.3)
    call=u.uid(); tag=u.uid()[:10]
    to=f'<sip:{ALIAS}@127.0.0.1:{u.PRODUCT[1]}>'
    origin=f'<sip:{u.PARENT}@127.0.0.1:{u.ADDR[1]}>;tag={tag}'
    def send(method,n,body=b'',target=to,uri=None):
        headers=[('Via',f'SIP/2.0/UDP 127.0.0.1:{u.ADDR[1]};rport;branch=z9hG4bK{u.uid()}'),('From',origin),('To',target),('Call-ID',call),('CSeq',f'{n} {method}'),('Max-Forwards','70'),('Contact',f'<sip:{u.PARENT}@127.0.0.1:{u.ADDR[1]}>')]
        if body:
            headers += [('Content-Type','application/sdp'),('Subject',f'{ALIAS}:{SSRC:010d},{u.PARENT}:0')]
        if uri is None: uri=to[1:-1]
        u.s.sendto(u.encode(f'{method} {uri} SIP/2.0',headers,body),u.PRODUCT)
    offer=(f'v=0\r\no={u.PARENT} 0 0 IN IP4 127.0.0.1\r\ns=Play\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=video {PORT} RTP/AVP 96\r\na=recvonly\r\na=rtpmap:96 PS/90000\r\ny={SSRC:010d}\r\n').encode()
    # Requests from the registered upper platform still require a permitted mapping and session type.
    good_to, good_call = to, call
    for name, sip_to, body, expected in [
        ('unmapped', to.replace(ALIAS, '34020000001320000999'), offer, '404'),
        ('unsupported_playback', to, offer.replace(b's=Play\r\n', b's=Playback\r\n'), '488'),
    ]:
        to, call = sip_to, u.uid()
        send('INVITE',1,body,target=sip_to)
        response=u.wait_event(lambda e:e[0]=='status' and e[1].get('call-id')==call and int(e[2].split()[1])>=200,5)
        assert response and response[2].split()[1]==expected, f'{name} did not return {expected}'
        send('ACK',1,target=response[1]['to'])
        u.emit('onvif_guard',case=name,status=int(expected))
    to, call = good_to, good_call
    send('INVITE',1,offer)
    reply=u.wait_event(lambda e:e[0]=='status' and e[1].get('call-id')==call and int(e[2].split()[1])>=200,25)
    assert reply and reply[2].split()[1]=='200', f'INVITE final: {reply[2] if reply else "timeout"}'
    assert ';tag=' in reply[1]['to']
    dialog_to=reply[1]['to']
    contact=reply[1].get('contact')
    dialog_uri=None
    if contact and '<sip:' in contact:
        dialog_uri=contact.split('<',1)[1].split('>',1)[0]
    send('ACK',1,target=dialog_to,uri=dialog_uri)
    packets=[]
    deadline=time.monotonic()+4
    while time.monotonic()<deadline:
        try: p,_=media.recvfrom(65535)
        except socket.timeout: continue
        if len(p)>12 and p[0]>>6==2 and p[1]&127==96 and struct.unpack_from('!I',p,8)[0]==SSRC:
            offset=12+4*(p[0]&15)
            if p[0]&16: offset+=4+4*struct.unpack_from('!H',p,offset+2)[0]
            packets.append(p[offset:len(p)-(p[-1] if p[0]&32 else 0)])
    assert len(packets)>10, f'RTP/PS packets: {len(packets)}'
    path=pathlib.Path(os.environ['CASCADE_EVIDENCE'])/'actual-upper.ps'
    path.write_bytes(b''.join(packets))
    video=subprocess.run(['ffprobe','-v','error','-select_streams','v:0','-show_entries','stream=codec_name,width,height','-of','csv=p=0',str(path)],capture_output=True,text=True,check=True)
    assert 'h264,320,180' in video.stdout, video.stdout
    frames=subprocess.run(['ffmpeg','-v','error','-i',str(path),'-frames:v','10','-f','framemd5','-'],capture_output=True,text=True,check=True)
    count=sum(1 for line in frames.stdout.splitlines() if line and not line.startswith('#'))
    assert count==10, count
    send('BYE',2,target=dialog_to,uri=dialog_uri)
    bye=u.wait_event(lambda e:e[0]=='status' and e[1].get('call-id')==call and e[1].get('cseq','').endswith('BYE'),5)
    assert bye and bye[2].split()[1]=='200', 'BYE confirmation'
    time.sleep(1)
    with urlopen('http://127.0.0.1:18082/index/api/getMediaList?secret=voglander-local-lab&app=onvif-preview', timeout=4) as rsp:
        import json
        closed=not json.load(rsp).get('data')
    assert closed, 'ONVIF proxy must be released after cascade BYE'
    u.emit('onvif_gb_play',rtp_packets=len(packets),decoded_frames=count,geometry='320x180',bye=True,proxy_closed=True)

if __name__=='__main__': main()
