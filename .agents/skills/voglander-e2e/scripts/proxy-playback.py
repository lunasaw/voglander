"""Native loopback acceptance: product UI commands and actual decoded proxy frames."""
import argparse
import configparser
import contextlib
from functools import partial
import hashlib
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import sqlite3
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1',0))
        return sock.getsockname()[1]

def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(3)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()

class Server:
    def __init__(self, root, stack, suffix, tz='UTC'):
        self.http,self.rtsp,self.rtmp=[port() for _ in range(3)]
        self.root=root/suffix
        self.root.mkdir()
        self.web=self.root/'www'
        self.web.mkdir()
        self.key=secrets.token_hex(24)
        cfg=configparser.ConfigParser(interpolation=None)
        cfg.optionxform=str
        with Path(os.environ['ZLM_CONFIG']).open() as source:
            cfg.read_file(source)
        for section in cfg.values():
            for field in ('port','sslport','tcpPort','icePort','iceTcpPort','signalingPort','signalingSslPort'):
                if field in section:
                    section[field]='0'
        # Clear inherited callbacks and external endpoints from the supplied template.
        cfg.remove_section('hook')
        for name in ('general','http','rtmp','rtsp','api','protocol','rtc','shell','rtp_proxy','hook'):
            if not cfg.has_section(name): cfg.add_section(name)
        for section, options in {
            'general':{'listen_ip':'127.0.0.1'},'http':{'port':self.http,'rootPath':self.web},
            'rtsp':{'port':self.rtsp},'rtmp':{'port':self.rtmp},
            'api':{'secret':self.key,'apiDebug':0},'protocol':{'mp4_save_path':self.web},
            'hook':{'enable':0}, 'rtc':{'externIP':'127.0.0.1'},
            'shell':{'port':0}, 'rtp_proxy':{'port':0},
        }.items():
            cfg[section].update({k:str(v) for k,v in options.items()})
        ini=self.root/'config.ini'
        with ini.open('w') as out:
            cfg.write(out,space_around_delimiters=False)
        log=stack.enter_context((self.root/'server.log').open('w'))
        proc=subprocess.Popen([os.environ['ZLM_BIN'],'-c',ini,'-t','2','--log-dir',self.root/'logs'],
                             cwd=self.root,env={**os.environ,'TZ':tz},stdout=log,stderr=log)
        stack.callback(stop,proc)
        self.wait(lambda:self.api('version'))
    @staticmethod
    def wait(get,timeout=15):
        end=time.monotonic()+timeout
        while time.monotonic()<end:
            try:
                if value:=get():
                    return value
            except OSError:
                pass
            time.sleep(.15)
        raise TimeoutError('No matching server result')
    def api(self,name,fields=None,body=False,check=True):
        fields=fields or {}
        query=urlencode({'secret':self.key,**({} if body else fields)})
        request=Request(f'http://127.0.0.1:{self.http}/index/api/{name}?{query}',
                        data=json.dumps(fields).encode() if body else None,
                        headers={'Content-Type':'application/json'} if body else {})
        with urlopen(request,timeout=10) as response:
            data=json.load(response)
        if check and data['code']!=0:
            raise AssertionError((name,data))
        return data
    def rtsp_url(self,app,stream):
        return f'rtsp://127.0.0.1:{self.rtsp}/{app}/{stream}'

def ffmpeg(*args,**kwargs):
    return subprocess.run(['ffmpeg','-hide_banner','-nostdin','-v','error',*map(str,args)],check=True,**kwargs)

def fixture(file):
    # Each one-second interval has a brighter background and a visible elapsed-time label.
    ffmpeg('-f','lavfi','-i','nullsrc=size=320x180:rate=10,geq=lum=20+6*floor(T):cb=128:cr=128',
           '-t',33,'-vf',r"drawtext=text='SOURCE %{pts\:hms}':x=15:y=15:fontsize=24:fontcolor=white",
           '-c:v','libx264','-profile:v','baseline','-preset','ultrafast','-threads',1,'-g',10,'-sc_threshold',0,
           '-movflags','faststart',file)

class SampleStream:
    def __init__(self,url,stack):
        self.frames=[]
        proc=subprocess.Popen(['ffmpeg','-nostdin','-v','error','-rtsp_transport','tcp','-analyzeduration','0',
                               '-probesize','4096','-i',url,'-an','-vf','crop=32:32:240:120,scale=1:1,format=gray',
                               '-vsync','0','-threads','1','-f','rawvideo','pipe:1'],stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
        stack.callback(stop,proc)
        def collect():
            while frame:=proc.stdout.read(1):
                # ffmpeg expands studio range to full range during yuv -> grayscale conversion.
                marker=round((frame[0]*219/255+16-20)/6)
                self.frames.append((time.monotonic(),marker))
        threading.Thread(target=collect,daemon=True).start()
    @property
    def latest(self):
        return self.frames[-1][1] if self.frames else None
    def window(self,duration):
        now=time.monotonic()
        time.sleep(duration)
        frames=[(round(t-now,3),m) for t,m in self.frames if t>=now]
        return {'frames':len(frames),'min_marker':min((m for _,m in frames),default=None),
                'max_marker':max((m for _,m in frames),default=None)}

def product(work, root, zlm_port, key, stack, stop, port, wait_for, evidence, source_url, proxy_key, target, drain):
    data = work/'vog-data'
    data.mkdir()
    redis_port, backend_port, edge_port = [port() for _ in range(3)]
    proc = subprocess.Popen([os.environ.get('REDIS_BIN','redis-server'),'--bind','127.0.0.1',
        '--port',str(redis_port),'--save','','--appendonly','no'],stdout=subprocess.DEVNULL)
    stack.callback(stop, proc)
    jar = os.environ['VOG_JAR_PATH']
    password = secrets.token_urlsafe(24)
    env = {**os.environ,'VOG_ADMIN_PASSWORD':password,'VOG_ZLM_SECRET':key,'VOG_JWT_SECRET':secrets.token_hex(32)}
    logfile = stack.enter_context((root/'lab/product.log').open('w'))
    spring = subprocess.Popen([os.environ.get('JAVA_BIN','java'),'-XX:ActiveProcessorCount=2','-Xmx570m',
        f'-Duser.home={data}','-jar',jar,'--spring.profiles.active=prod,repo,inte',
        f'--server.port={backend_port}','--server.address=127.0.0.1',
        '--spring.data.redis.host=127.0.0.1',f'--spring.data.redis.port={redis_port}',
        f'--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:{data}/app.db?journal_mode=WAL&busy_timeout=5000',
        '--local.sip.enable=false','--local.sip.server.enabled=false','--local.sip.client.enabled=false',
        '--voglander.bootstrap.local-media=true','--local.zlm.host=127.0.0.1',f'--local.zlm.port={zlm_port}',
        '--local.zlm.server-id=zlm-lab','--local.zlm.secret=${VOG_ZLM_SECRET}',
        '--voglander.bootstrap.admin-password=${VOG_ADMIN_PASSWORD}',
        '--springdoc.api-docs.enabled=false','--springdoc.swagger-ui.enabled=false'],
        env=env,cwd=work,stdout=logfile,stderr=logfile)
    stack.callback(stop, spring)
    backend = f'http://127.0.0.1:{backend_port}'
    wait_for(lambda:urlopen(backend+'/api/v1/health',timeout=2).status==200,40)
    # Seed only this run's disposable database; the source is generated in this process.
    with sqlite3.connect(data/'app.db') as db:
        db.execute(
            "INSERT INTO tb_stream_proxy(id,app,stream,url,status,online_status,proxy_key,server_id,extend) "
            "VALUES(42,'proxy','clock',?,1,1,?,'zlm-lab',?)",
            (source_url,proxy_key,json.dumps({'schema':'rtsp','vhost':'__defaultVhost__'})),
        )
    try:
        urlopen(backend+'/api/v1/proxy-playback/42',timeout=3)
        raise AssertionError('Anonymous playback capability request unexpectedly accepted')
    except HTTPError as response:
        assert response.code == 401, response.code
    capability = '/api/v1/media-node-capabilities/zlm-lab'
    try:
        urlopen(backend+capability,timeout=3)
        raise AssertionError('Anonymous request unexpectedly accepted')
    except HTTPError as error:
        assert error.code==401,error.code
    class Edge(SimpleHTTPRequestHandler):
        def log_message(self,*args): pass
        def do_GET(self):
            if self.path.startswith('/api/'):
                return self.forward()
            if not Path(self.translate_path(self.path)).is_file():
                self.path='/index.html'
            return super().do_GET()
        def do_POST(self): self.forward()
        def forward(self):
            uri = backend+self.path.removeprefix('/api')
            headers = {k:v for k,v in self.headers.items() if k.lower() in ('authorization','content-type','x-node-key','range')}
            body = self.rfile.read(int(self.headers.get('Content-Length',0))) if self.command=='POST' else None
            try:
                result = urlopen(Request(uri,headers=headers,data=body,method=self.command),timeout=8)
            except HTTPError as error:
                result = error
            with result:
                if '/media-preview/flv?' in self.path and result.code == 200:
                    self.send_response(result.code)
                    self.send_header('Content-Type',result.headers.get('Content-Type','video/x-flv'))
                    self.end_headers()
                    try:
                        while chunk:=result.read1(8192):
                            self.wfile.write(chunk)
                            self.wfile.flush()
                    except (OSError, ValueError):
                        pass
                    return
                data = result.read()
                self.send_response(result.code)
                self.send_header('Content-Type',result.headers.get('Content-Type','application/json'))
                for name in ('Content-Range','Accept-Ranges'):
                    if result.headers.get(name): self.send_header(name,result.headers[name])
                self.send_header('Content-Length',str(len(data)))
                self.end_headers()
                self.wfile.write(data)
    dist = Path(os.environ['VOG_DIST'])
    edge = ThreadingHTTPServer(('127.0.0.1',edge_port),partial(Edge,directory=dist))
    threading.Thread(target=edge.serve_forever,daemon=True).start()
    stack.callback(edge.shutdown)
    from playwright.sync_api import sync_playwright
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(executable_path=os.environ.get('CHROMIUM_EXECUTABLE'))
        page = browser.new_page(viewport={'width':1440,'height':1000},timezone_id='UTC')
        page.route('**/*',lambda route:route.continue_() if route.request.url.startswith(f'http://127.0.0.1:{edge_port}/') else route.abort())
        site = f'http://127.0.0.1:{edge_port}/'
        trace = []
        page.on('response', lambda r: trace.append((r.request.method,re.sub(r'/file/[^?]+','/file/{clip}',r.url.split('?')[0]),r.status)) if '/api/' in r.url else None)
        page.goto(site)
        page.get_by_role('textbox',name=re.compile('请输入用户名|username',re.I)).fill('admin')
        page.locator('input[type=password]').fill(password)
        try:
            with page.expect_response(lambda r:r.url.endswith('/api/auth/login') and r.request.method=='POST') as login:
                page.get_by_role('button', name='login', exact=True).click()
            login_result = login.value.json()
            assert login_result['code']==0
            page.wait_for_function("!location.hash.includes('/auth/login')")
            page.goto(site+'#/media/stream-proxy')
            row=page.get_by_role('row').filter(has_text='clock').first
            row.wait_for(timeout=20000)
            open_preview=page.get_by_text(re.compile(r'^播\s*放$')).first
            open_preview.click(timeout=8000)
            dialog=page.get_by_role('dialog')
            panel=dialog.get_by_role('heading',name='代理源播放控制').locator('..')
            panel.wait_for()
            first_frame=page.wait_for_function(
                "(()=>{const v=document.querySelector('[role=dialog] video');return v?.videoWidth===320 && v.getVideoPlaybackQuality().totalVideoFrames>0})()",
                timeout=12000)
            assert first_frame.json_value() is True
            def click(label):
                with page.expect_response(lambda r:'/api/v1/proxy-playback/42' in r.url
                    and r.request.method=='POST', timeout=10000) as call:
                    panel.get_by_role('button',name=label).click()
                payload=call.value.json()
                assert payload['code']==0 and payload['data'] is True, payload
            def seek(seconds):
                panel.get_by_role('spinbutton',name='跳转位置（秒）').fill(str(seconds))
                click(re.compile(r'^跳\s*转$'))
            def browser_marker(low,high):
                return page.wait_for_function("""([lo,hi])=>{
                    const v=document.querySelector('[role=dialog] video');
                    if(!v?.videoWidth||v.getVideoPlaybackQuality().totalVideoFrames<2)return false;
                    const canvas=document.createElement('canvas'); canvas.width=v.videoWidth; canvas.height=v.videoHeight;
                    const ctx=canvas.getContext('2d');ctx.drawImage(v,0,0);
                    const level=ctx.getImageData(240,120,1,1).data[0];
                    return level>=lo && level<=hi && level;
                }""",arg=[low,high],timeout=6500).json_value()
            seek(3)
            target.wait(lambda:drain.latest is not None and 3<=drain.latest<6,6)
            browser_before=browser_marker(20,100)
            baseline=drain.window(1.6)
            click('暂停源')
            time.sleep(.65)
            paused=drain.window(1.2)
            click('恢复源')
            resumed=drain.window(1.5)
            before_seek=drain.latest
            seek(20)
            target.wait(lambda:drain.latest is not None and 20<=drain.latest<=22,6)
            landing=drain.latest
            browser_after=browser_marker(132,213)
            panel.get_by_role('combobox',name='播放倍速').select_option('2')
            click('应用倍速')
            fast=drain.window(1.8)
            assert baseline['frames'] >= 10,baseline
            assert paused['frames'] <= 1,paused
            assert resumed['frames'] >= 10,resumed
            assert before_seek < 18 and landing >= 20,(before_seek,landing)
            assert fast['frames'] >= (1.8/1.6)*baseline['frames']*1.5,fast
            page.screenshot(path=evidence/'proxy-full-page.png')
            zlm=target.api('version').get('data')
            return dict(anonymous_http=401,browser_flv_first_frame=True,browser_brightness_before=browser_before,browser_brightness_after=browser_after,baseline=baseline,paused=paused,resumed=resumed,
                        before_seek=before_seek,seek_landing=landing,double_speed=fast,
                        zlm_version=zlm)

        finally:
            (evidence/'product-http.json').write_text(json.dumps({'url':page.url.split('?')[0],'requests':trace},indent=2))
def file_hash(path):
    with open(path, 'rb') as data:
        return hashlib.file_digest(data, 'sha256').hexdigest() if hasattr(hashlib, 'file_digest') else _sha256(data)


def _sha256(data):
    digest = hashlib.sha256()
    for chunk in iter(lambda: data.read(1024 * 1024), b''):
        digest.update(chunk)
    return digest.hexdigest()


def preflight():
    requirements = {
        'ZLM_BIN': 'native ZLMediaKit MediaServer executable',
        'ZLM_CONFIG': 'clean ZLM config.ini template',
        'VOG_JAR_PATH': 'packaged Voglander JAR',
        'VOG_DIST': 'shared frontend production dist directory',
    }
    for key, use in requirements.items():
        value = os.environ.get(key)
        if not value:
            raise SystemExit(f'Missing {key}: {use}')
        path = Path(value).expanduser().resolve()
        if not (path / 'index.html' if key == 'VOG_DIST' else path).is_file():
            raise SystemExit(f'Invalid {key}: expected {use}')
        if key == 'ZLM_BIN' and not os.access(path, os.X_OK):
            raise SystemExit(f'{key} is not executable')
        os.environ[key] = str(path)
    for tool in ('ffmpeg', os.environ.get('JAVA_BIN','java'), os.environ.get('REDIS_BIN','redis-server')):
        if not shutil.which(tool):
            raise SystemExit(f'Missing executable: {tool}')
    browser = os.environ.get('CHROMIUM_EXECUTABLE')
    if browser and not shutil.which(browser):
        raise SystemExit('CHROMIUM_EXECUTABLE is not executable')
    try:
        import playwright.sync_api
    except ImportError:
        raise SystemExit('Install playwright in the active Python environment and prepare Chromium') from None
    for key in ('NO_PROXY', 'no_proxy'):
        os.environ[key] = ','.join(filter(None, [os.environ.get(key), '127.0.0.1', 'localhost']))


def main():
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument('--output', type=Path, help='New directory for private output and browser evidence')
    options.add_argument('--preflight', action='store_true', help='Check prerequisites without starting any services')
    args = options.parse_args()
    preflight()
    if args.preflight:
        print('Prerequisites found; no media or product behavior was tested.')
        return
    os.umask(0o077)
    out = args.output.resolve() if args.output else Path(tempfile.mkdtemp(prefix='vog-proxy-evidence-'))
    if args.output:
        out.mkdir(parents=True, exist_ok=False)
    print(f'Private evidence directory: {out}', flush=True)
    (out/'lab').mkdir()
    (out/'artifacts.json').write_text(json.dumps({
        'zlm_sha256': file_hash(os.environ['ZLM_BIN']),
        'backend_jar_sha256': file_hash(os.environ['VOG_JAR_PATH']),
        'frontend_index_sha256': file_hash(Path(os.environ['VOG_DIST'])/'index.html'),
    }, indent=2)+'\n')
    with tempfile.TemporaryDirectory(prefix='work-', dir=out) as temp, contextlib.ExitStack() as stack:
        work = Path(temp)
        source, target = Server(work,stack,'source'), Server(work,stack,'proxy')
        movie = source.web/'clock.mp4'
        fixture(movie)
        upstream = {'vhost':'__defaultVhost__','app':'vod','stream':'clock'}
        source.api('loadMP4File',{**upstream,'file_path':str(movie),'file_repeat':1,'auto_close':0})
        source_url = source.rtsp_url('vod','clock')
        proxy = {'vhost':'__defaultVhost__','app':'proxy','stream':'clock'}
        created = target.api('addStreamProxy',{**proxy,'url':source_url,'rtp_type':0,'retry_count':0})
        key = created.get('data', {}).get('key') if isinstance(created.get('data'), dict) else None
        if not key:
            raise AssertionError('ZLM returned success without the registered proxy key')
        drain = SampleStream(target.rtsp_url('proxy','clock'),stack)
        target.wait(lambda:len(drain.frames)>12,12)
        info = product(work,out,target.http,target.key,stack,stop,port,target.wait,out,
                       source_url,key,target,drain)
        (out/'proxy-browser-data-plane.json').write_text(json.dumps(info,indent=2)+'\n')
        print(json.dumps(info,indent=2))


if __name__ == '__main__':
    main()
