import assert from 'node:assert/strict';
import { createReadStream, statSync } from 'node:fs';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import path from 'node:path';
import { createRequire } from 'node:module';

const env = process.env;
const fixture = env.GB_TALK_EVENTS;
const dist = path.resolve(env.VOG_FRONTEND_DIST);
const output = path.resolve(env.GB_TALK_EVIDENCE);
const target = 'http://127.0.0.1:28781';
const deviceId = '34020000001320000091';
const channelId = '34020000001320000092';
const { chromium } = createRequire(path.resolve(env.VOG_PLAYWRIGHT, 'package.json'))('playwright');
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.svg': 'image/svg+xml', '.woff2': 'font/woff2' };
await mkdir(output, { recursive: true });

const proxy = createServer((req,res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  if (url.pathname.startsWith('/api/')) {
    const q = request(target + url.pathname.slice(4) + url.search, {
      method: req.method, headers: { ...req.headers, host: new URL(target).host }
    }, reply => { res.writeHead(reply.statusCode, reply.headers); reply.pipe(res); });
    q.on('error', () => { if (!res.headersSent) res.statusCode = 502; res.end(); });
    res.on('close', () => q.destroy());
    req.pipe(q);
    return;
  }
  let file = path.resolve(dist, '.' + decodeURIComponent(url.pathname));
  if (file !== dist && !file.startsWith(dist + path.sep)) { res.writeHead(404).end(); return; }
  try { if (!statSync(file).isFile()) file = path.join(dist, 'index.html'); }
  catch { file = path.join(dist, 'index.html'); }
  res.setHeader('Content-Type', mime[path.extname(file)] ?? 'application/octet-stream');
  createReadStream(file).on('error', () => { if (!res.headersSent) res.statusCode = 404; res.end(); }).pipe(res);
});
await new Promise(resolve => proxy.listen(28782, '127.0.0.1', resolve));
const site = `http://127.0.0.1:${proxy.address().port}`;
const browser = await chromium.launch({ executablePath: env.CHROME, args: [
  '--no-sandbox', '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream',
  `--use-file-for-fake-audio-capture=${path.resolve(env.GB_TALK_WAV)}`,
] });
const context = await browser.newContext({ locale: 'zh-CN', viewport: { width: 1440, height: 1000 }, permissions: ['microphone'] });
await context.addInitScript(() => {
  const original = AudioContext.prototype.createAnalyser;
  window.__talkAnalyzers = [];
  AudioContext.prototype.createAnalyser = function () {
    const analyser = original.call(this);
    window.__talkAnalyzers.push({ analyser, sampleRate: this.sampleRate });
    return analyser;
  };
});
const page = await context.newPage();
const checks = {};
let token;
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
async function until(f, timeout = 12000) {
  for(const deadline = Date.now() + timeout; Date.now() < deadline;) {
    const result = await f();
    if(result) return result;
    await sleep(200);
  }
  throw new Error('Expected state was not observed');
}
async function trace() {
  return (await readFile(fixture, 'utf8')).trim().split('\n').flatMap(line => {
    try { return [JSON.parse(line)]; } catch { return []; }
  });
}
async function api(endpoint, method = 'GET', data) {
  return fetch(target + '/api/v1/live/talk' + endpoint, {
    method, signal: AbortSignal.timeout(2500),
    headers: { ...(token ? { Authorization: 'Bearer ' + token } : {}),
      ...(data ? { 'Content-Type': 'application/json' } : {}) },
    body: data ? JSON.stringify(data) : undefined,
  });
}
try {
  await page.route('**/*', route => {
    const u = new URL(route.request().url());
    if (['http:', 'https:'].includes(u.protocol) && u.origin !== site && u.origin !== target && u.origin !== "http://127.0.0.1:28783")
      return route.abort();
    return route.continue();
  });
  page.on('pageerror', error => console.log('browser error', error.name, error.message));
  await page.goto(site + '/#/auth/login');
  await page.locator('input').first().fill('admin');
  await page.locator('input[type=password]').fill(env.LAB_PASSWORD);
  const request = page.waitForResponse(r => r.url().endsWith('/auth/login') && r.request().method() === 'POST');
  await page.locator('input[type=password]').press('Enter');
  token = (await (await request).json()).data?.accessToken;
  assert.ok(token, 'real application authenticated');
  const node = await fetch(target + '/api/v1/mediaNode/insert', {
    method: 'POST', signal: AbortSignal.timeout(4000),
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ serverId: 'zlm-lab', name: 'Talk fixture media',
      host: 'http://127.0.0.1:28783', secret: env.GB_TALK_ZLM_SECRET, enabled: true, hookEnabled: true, weight: 1 }),
  });
  const nodeResult = await node.json();
  assert.equal(nodeResult.code, 0, nodeResult.msg);

  await until(async () => (await trace()).find(x => x.event === 'registered'));
  await page.waitForURL(u => !u.hash.includes('/auth/login'));
  await page.getByText('设备管理', { exact: true }).first().waitFor();
  await page.getByText('登录成功', { exact: true }).waitFor({ state: 'hidden' });
  await page.goto(site + '/#/device/list');
  const row = page.getByRole('row').filter({ hasText: deviceId });
  await row.waitFor();
  await page.getByText('详情', { exact: true }).filter({ visible: true }).last().click();
  const liveButton = page.getByRole('button', { name: '实时点播', exact: true });
  await page.getByText(/34020000001320000092/).first().waitFor();
  await liveButton.click();
  const talk = page.getByRole('button', { name: '按住说话' });
  await talk.waitFor({ timeout: 30000 });
  await page.waitForFunction(() => [...document.querySelectorAll('video')].some(v =>
    v.videoWidth > 0 && v.getVideoPlaybackQuality().totalVideoFrames > 0), { timeout: 30000 });
  const first = (await trace()).length;
  const down = async () => {
    await talk.scrollIntoViewIfNeeded();
    const box = await talk.boundingBox();
    assert.ok(box);
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.mouse.down();
    await page.getByRole('button', { name: '正在喊话，松开停止' }).waitFor({ timeout: 12000 });
  };
  await down();
  const media = await until(async () => (await trace()).slice(first)
    .find(x => x.event === 'media' && x.packets >= 20 && x.rms > 50 && x.tone_hz === 1000));
  const liveTrace = (await trace()).slice(first);
  assert.ok(liveTrace.some(x => x.event === 'invite' && x.addressed_to_channel) && liveTrace.some(x => x.event === 'ack'));
  const conflict = await api('', 'POST', { deviceId, channelId });
  assert.equal(conflict.status, 409);
  await page.screenshot({ path: path.join(output, 'gb28181-talk-active.png') });
  await page.mouse.up();
  const released = await until(async () => (await trace()).slice(first).find(x => x.event === 'bye'));
  assert.ok(released.packets >= media.packets);
  assert.ok(released.millis_since_audio < 2000);
  checks.runtimeMicToDevice = { packets: media.packets, toneHz: media.tone_hz, rms: media.rms, concurrentSpeakerBlocked: true };
  checks.pointerRelease = { stopped: true, packets: released.packets };
  const closing = (await trace()).length;
  await down();
  await until(async () => (await trace()).slice(closing).find(x => x.event === 'media'));
  await page.keyboard.press('Escape');
  await until(async () => (await trace()).slice(closing).find(x => x.event === 'bye'));
  await page.mouse.up();
  checks.modalCloseStopsTalk = true;
  await liveButton.click();
  await talk.waitFor();
  const lost = (await trace()).length;
  await down();
  await until(async () => (await trace()).slice(lost).find(x => x.event === 'media'));
  await context.setOffline(true);
  const expired = await until(async () => (await trace()).slice(lost).find(x => x.event === 'bye'));
  assert.ok(expired.millis_since_audio >= 2000 && expired.millis_since_audio <= 6500);
  await page.mouse.up();
  await context.setOffline(false);
  checks.disconnectLeaseCloses = { elapsedAfterAudioMs: expired.millis_since_audio };
  const duplex = (await trace()).length;
  await page.getByRole('button', { name: '开始双向对讲' }).click();
  await page.getByRole('button', { name: '结束双向对讲' }).waitFor();
  await page.getByText('麦克风已开 · 收到设备声音').waitFor();
  const heard = await page.waitForFunction(() => {
    for (const { analyser, sampleRate } of window.__talkAnalyzers ?? []) {
      const data = new Float32Array(analyser.fftSize);
      analyser.getFloatTimeDomainData(data);
      const rms = Math.sqrt(data.reduce((s,x) => s + x*x, 0) / data.length);
      const power = (hz) => {
        let co = 0, si = 0;
        for (let i = 0; i < data.length; i++) {
          const step = 2 * Math.PI * hz * i / sampleRate;
          co += data[i] * Math.cos(step);
          si += data[i] * Math.sin(step);
        }
        return co * co + si * si;
      };
      if (rms > 0.015 && power(700) > 3 * Math.max(power(500), power(1000)))
        return { toneHz: 700, rms: Number(rms.toFixed(3)) };
    }
  }, undefined, { timeout: 6000 });
  const browserAudio = await heard.jsonValue();
  const deviceAudio = await until(async () => (await trace()).slice(duplex)
    .find(x => x.event === 'media' && x.packets >= 20 && x.rms > 50 && x.tone_hz === 1000));
  const combined = (await trace()).slice(duplex);
  assert.equal(combined.filter(x => x.event === 'invite' && x.duplex && x.addressed_to_channel).length, 1);
  assert.ok(combined.some(x => x.event === 'return_media' && x.tone_hz === 700));
  assert.ok(!combined.some(x => x.event === 'bye'), 'both independent tones decoded before the same dialog ends');
  await page.screenshot({ path: path.join(output, 'gb28181-duplex-active.png') });
  await page.getByRole('button', { name: '结束双向对讲' }).click();
  await until(async () => (await trace()).slice(duplex).find(x => x.event === 'bye'));
  checks.sameDialogFullDuplex = { deviceDecoded: { toneHz: deviceAudio.tone_hz, packets: deviceAudio.packets }, browserPlayed: browserAudio,
    concurrent: true, stopped: true };
  await writeFile(path.join(output, 'result.json'), JSON.stringify(checks, null, 2));
} catch (error) {
  if (!page.url().includes('/auth/login')) {
    const body = await page.locator('body').innerText().catch(() => '');
    console.log('last non-login page', new URL(page.url()).hash, body.replace(/\s+/g, ' ').slice(0, 400));
    await page.screenshot({ path: path.join(output, 'gb28181-diagnostic.png') }).catch(() => {});
  }
  throw error;
} finally {
  await browser.close();
  proxy.closeAllConnections();
  await new Promise(resolve => proxy.close(resolve));
}
