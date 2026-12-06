// Test-only Chromium harness. Every peer must present actual H.264 frames.
import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(process.env.MEDIA_BENCH_PLAYWRIGHT).href);
const [input, output, ...levelsArgs] = process.argv.slice(2);
const { cameras, hold, base } = JSON.parse(await readFile(input, 'utf8'));
assert.match(base, /^http:\/\/127\.0\.0\.1:\d+$/);
const levels = levelsArgs.map(Number);
const browser = await chromium.launch({
  executablePath: process.env.MEDIA_BENCH_CHROME,
  headless: true,
  args: ['--allow-loopback-in-peer-connection', '--autoplay-policy=no-user-gesture-required',
    '--disable-gpu', '--disable-renderer-backgrounding', '--disable-backgrounding-occluded-windows',
    '--force-webrtc-ip-handling-policy=default_public_and_private_interfaces'],
});
const report = { chromium: browser.version(), stages: [] };
try {
  const page = await browser.newPage({viewport:{width:1200,height:860}});
  await page.goto(base + '/lab-e2e/index.html', {waitUntil:'domcontentloaded'});
  const token = await page.evaluate(async password => {
    const r = await fetch('/auth/login', {method:'POST', headers:{'Content-Type':'application/json'},
      body: JSON.stringify({username:'admin',password})});
    if (!r.ok) throw new Error('Fixture login failed: ' + r.status);
    const body = await r.json();
    if (!body.data?.accessToken) throw new Error('No access token from fixture');
    return body.data.accessToken;
  }, process.env.LAB_PASSWORD || 'admin123');

  for (const target of levels) {
    const rows = await page.evaluate(async ({target, cameras, hold, token}) => {
      const stageStart = performance.now();
      const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
      const api = async (url, method='GET', body) => {
        const response = await fetch(url, {method, headers:{Authorization:'Bearer '+token,'Content-Type':'application/json'},
          body:body ? JSON.stringify(body):undefined, signal: AbortSignal.timeout(9000)});
        if (!response.ok) throw new Error('http_'+response.status);
        const json = await response.json();
        if (json.code !== 0) throw new Error('api_'+json.code);
        return json.data;
      };
      const grid = document.createElement('div');
      grid.style.cssText = 'display:grid;grid-template-columns:repeat(5,180px);gap:3px;position:fixed;top:8px;left:8px;z-index:99;background:#222';
      document.body.append(grid);
      try {
        return await Promise.all(Array.from({length:target}, async (_, i) => {
          const camera = cameras[i % cameras.length];
          const device = '/api/v1/onvif/devices/' + camera.id;
          const output = {viewer:i+1,camera:camera.lane};
          let stream, pc, video, timeout, frameWatch;
          let presented = 0;
          try {
            stream = await api(device + '/preview','POST',{profile:camera.profile});
            output.provision_ms = +(performance.now()-stageStart).toFixed(1);
            const params = new URLSearchParams(Object.fromEntries(['node','vhost','app','stream'].map(k=>[k,stream[k]])));
            pc = new RTCPeerConnection({iceServers:[]});
            video = document.createElement('video');
            video.width = 176;
            video.height = 99;
            video.autoplay = true;
            video.muted = true;
            video.playsInline = true;
            grid.append(video);
            pc.addTransceiver('video',{direction:'recvonly'});
            pc.addTransceiver('audio',{direction:'recvonly'});
            pc.ontrack = event => {
              if (event.track.kind === 'video') {
                video.srcObject = new MediaStream([event.track]);
                void video.play().catch(()=>{});
              }
            };
            const first = new Promise(resolve => {
              const frame = (_, info) => {
                if (info.width === 320 && info.height === 180 && info.presentedFrames > 0) {
                  presented = info.presentedFrames;
                  if (output.first_frame_ms === undefined) {
                    output.first_frame_ms = +(performance.now()-stageStart).toFixed(1);
                    resolve(true);
                  }
                }
                frameWatch = video.requestVideoFrameCallback(frame);
              };
              frameWatch = video.requestVideoFrameCallback(frame);
              timeout = setTimeout(()=>resolve(false),12500);
            });
            await pc.setLocalDescription(await pc.createOffer());
            const sdp = await api('/api/v1/media-preview/webrtc?'+params,'POST',{sdp:pc.localDescription.sdp});
            await pc.setRemoteDescription({type:'answer',sdp});
            if (!await first) return {...output,outcome:'no_frame',connection:pc.connectionState};
            clearTimeout(timeout);
            await delay(hold * 1000);
            let decoded = 0;
            for (const entry of (await pc.getStats()).values()) {
              if (entry.type==='inbound-rtp' && (entry.kind==='video'||entry.mediaType==='video')) decoded += entry.framesDecoded ?? 0;
            }
            output.active_end_ms = +(performance.now()-stageStart).toFixed(1);
            const outcome = presented >= hold*7 && decoded >= hold*7 ? 'ok' : 'underflow';
            return {...output,outcome,presented_frames:presented,decoded_frames:decoded,connection:pc.connectionState};
          } catch (error) {
            const status = /^(?:api|http)_[0-9]{3}$/.test(error.message) ? error.message : error.name;
            return {...output,outcome:status};
          } finally {
            clearTimeout(timeout);
            if (video && frameWatch !== undefined) video.cancelVideoFrameCallback(frameWatch);
            pc?.close();
            video?.remove();
            if (stream) await api(device + '/preview/' + stream.stream,'DELETE');
          }
        }));
      } finally {
        grid.remove();
      }
    }, {target,cameras,hold,token});
    const passed = rows.filter(row=>row.outcome==='ok');
    const edges = passed.flatMap(row=>[[row.first_frame_ms,1],[row.active_end_ms,-1]])
      .sort((a,b)=>a[0]-b[0]||a[1]-b[1]);
    let active=0, peakActive=0;
    for (const [,delta] of edges) { active+=delta; peakActive=Math.max(peakActive,active); }
    const first = passed.map(row=>row.first_frame_ms).sort((a,b)=>a-b);
    const outcomes = {};
    for (const row of rows) outcomes[row.outcome] = (outcomes[row.outcome]||0)+1;
    const stage = {attempted:target,peak_simultaneously_decoding:peakActive,outcomes,
      first_frame_p95_ms:first.at(Math.ceil(.95*first.length)-1)??null,peers:rows};
    report.stages.push(stage);
    await writeFile(output,JSON.stringify(report,null,2)+'\n');
    console.log(JSON.stringify({...stage,peers:undefined}));
    assert.equal(passed.length, Math.min(24,target), JSON.stringify(outcomes));
    assert.equal(peakActive,passed.length,'accepted peers must overlap');
    assert.deepEqual(Object.keys(outcomes).filter(key=>!['ok','http_429'].includes(key)),[]);
  }
} finally {
  await browser.close();
}
