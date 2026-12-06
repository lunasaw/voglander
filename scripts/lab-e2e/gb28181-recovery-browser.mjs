import assert from 'node:assert/strict';
import { mkdir, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { createRequire } from 'node:module';
// Run from the frontend project, or pass its installed workspace root explicitly.
const browserRequire = createRequire(resolve(process.env.VOG_FRONTEND_PROJECT ?? '.', 'package.json'));
const { chromium } = browserRequire('playwright');
const output = process.env.VOG_SMOKE_OUTPUT ?? 'test-results/gb-recovery';
const restartMarker = process.env.VOG_ZLM_RESTART_MARKER;
const base = new URL(process.env.VOG_BASE_URL ?? 'http://127.0.0.1:8080');
const vod = base.origin;
const password = process.env.VOG_ADMIN_PASSWORD;
const width = Number(process.env.VOG_TEST_WIDTH ?? '640');
// The fault injection stops a simulator and requests an actual media-process restart.
// Never aim it at a deployed environment, including one exposed with port forwarding.
assert.equal(process.env.VOG_ISOLATED_RECOVERY_TEST, '1', 'Prepare an isolated simulator first');
assert(['127.0.0.1', 'localhost', '[::1]'].includes(base.hostname), 'Use a local test origin');
assert(restartMarker && password && Number.isInteger(width) && width > 0);
await mkdir(output, { recursive: true });
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
  args: ['--no-sandbox', '--disable-dev-shm-usage', '--allow-loopback-in-peer-connection', '--force-webrtc-ip-handling-policy=default_public_and_private_interfaces'] });
const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
const deviceId = process.env.VOG_TEST_DEVICE_ID ?? '34020000001320000011';
const channelId = process.env.VOG_TEST_CHANNEL_ID ?? '34020000001320000001';
const report=[];
const log = (step, detail={}) => {
  const item = { at: new Date().toISOString(), step, ...detail }; report.push(item); console.log(item);
};
try {
  await page.goto(vod, { waitUntil: 'domcontentloaded', timeout: 90000 });
  await page.getByRole('textbox', { name: '请输入用户名' }).fill('admin', { timeout: 90000 });
  await page.locator('input[type=password]').fill(password);
  const login = page.waitForResponse(r=>r.url().endsWith('/api/auth/login')&&r.request().method()==='POST');
  await page.getByRole('button', {name:'login',exact:true}).click();
  const logged = await (await login).json(); assert.equal(logged.code, 0);
  const token = logged.data.accessToken;
  await page.waitForURL(url=>!url.hash.startsWith('#/auth/'));
  const auth = { Authorization:'Bearer '+token };
  const api = async (path, method='GET', data) => {
    const response=await page.request.fetch(vod+'/api/api/v1'+path, { method, headers:auth, ...(data===undefined?{}:{data}) });
    const body = await response.json(); assert.equal(body.code,0,body.msg); return body.data;
  };
  let starts=0;
  page.on('request', r => {
    if (r.url().endsWith('/api/v1/live/start') && r.postDataJSON()?.recover === true) {
      starts++; log('browser recover request', {attempt:starts});
    }
  });
  function onFrame() {
    return page.waitForFunction((width) => {
      const v = document.querySelector('video[aria-label="通道视频"]');
      return v?.videoWidth === width && v.currentTime > 1 && v.getVideoPlaybackQuality()?.totalVideoFrames > 5;
    }, width, { timeout: 50_000 });
  }
  const fixture = await api("/deviceChannel/getPage?page=1&size=20","POST",{deviceId}); assert.equal(fixture?.items?.[0]?.channelId, channelId, JSON.stringify(fixture));
  await page.goto(vod+'/#/device/channel/'+deviceId, { waitUntil:'domcontentloaded' });
  await page.getByRole('row').filter({hasText:channelId}).getByRole('button',{name:'实时点播',exact:true}).click({timeout:90000});
  await onFrame();
  const id='gb_live_'+deviceId+'_'+channelId;
  const first = await api('/live/'+id);
  log('initial real WebRTC frames', { width });
  await page.screenshot({path:join(output,'initial.png')});
  await new Promise(r=>setTimeout(r,3000));
  let response = page.waitForResponse(async r => r.url().endsWith('/api/v1/live/start') && r.request().postDataJSON()?.recover === true && (await r.json()).code===0, {timeout:55000});
  await api('/lab/client/push/stop','POST',{});
  const afterCamera=(await (await response).json()).data;
  assert.notEqual(afterCamera.callId, first.callId);
  await onFrame();
  log('camera interruption resumes browser decoded WebRTC', { newSipDialog:true });
  await page.screenshot({path:join(output,'camera-recovered.png')});
  await new Promise(r=>setTimeout(r,3000));
  response = page.waitForResponse(async r => r.url().endsWith('/api/v1/live/start') && r.request().postDataJSON()?.recover === true && (await r.json()).code===0, {timeout:65000});
  await writeFile(restartMarker, 'restart test media node\n');
  const afterZlm=(await (await response).json()).data;
  assert.notEqual(afterZlm.callId,afterCamera.callId);
  await onFrame();
  log('real ZLM restart resumes browser decoded WebRTC', { newSipDialog:true, browserRecoverRequests:starts });
  await page.screenshot({path:join(output,'zlm-recovered.png')});
  await new Promise(r=>setTimeout(r,3000));
  const stopping=page.waitForResponse(r=>r.url().endsWith('/api/v1/live/stop'));
  await page.getByRole('button',{name:/^停\s*止$/}).click();
  assert.equal((await (await stopping).json()).code,0);
  await new Promise(r=>setTimeout(r,1800));
  await page.getByRole('button',{name:'云端录像',exact:true}).click();
  const timelineResponse=page.waitForResponse(r=>r.url().includes('/api/v1/cloud-recordings/timeline'));
  await page.getByRole('button',{name:'查询云录像'}).click();
  const timeline=(await (await timelineResponse).json()).data;
  assert.equal(timeline.complete,true);
  assert(timeline.segments.length>=3 && timeline.gaps.length>=2,JSON.stringify(timeline));
  const timelinePane=page.getByRole('region',{name:'云端录像时间轴'});
  await timelinePane.getByText('无可用录像：',{exact:false}).first().waitFor();
  await page.screenshot({path:join(output,'timeline.png')});
  await page.getByRole('button',{name:'播放云录像'}).first().click();
  await page.waitForFunction((width) => {
    const v = document.querySelector('video[aria-label="云端录像视频"]');
    return v?.videoWidth === width && v.currentTime > 0.2;
  }, width, { timeout: 12_000 });
  log('recorded segments/gaps rendered, archived browser frames decoded', {segments:timeline.segments.length,gaps:timeline.gaps.length});
  await writeFile(join(output,'summary.json'), JSON.stringify(report,null,2)+'\n');
} catch (e) {
  console.error(await page.locator('body').ariaSnapshot().catch(()=>''));
  await page.screenshot({path:join(output,'failed.png')}).catch(()=>{});
  throw e;
} finally {await browser.close();}
