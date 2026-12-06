import assert from 'node:assert/strict';
import { createReadStream, statSync } from 'node:fs';
import { mkdir, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import path from 'node:path';
import { createRequire } from 'node:module';

const env = process.env;
const dist = path.resolve(env.VOG_FRONTEND_DIST);
const output = path.resolve(env.CASCADE_RUN);
const target = 'http://127.0.0.1:19181';
const deviceId = '34020000002000000098';
const channelId = '34020000001320000094';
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
await new Promise(resolve => proxy.listen(19183, '127.0.0.1', resolve));
const site = `http://127.0.0.1:${proxy.address().port}`;
const browser = await chromium.launch({executablePath: env.CHROME, args: ['--no-sandbox', '--no-proxy-server']});
const page = await browser.newPage({locale: 'zh-CN', viewport: {width:1440,height:1000}});
const lease = `gb_live_${deviceId}_${channelId}`;
async function nodeHasStream(port, app, stream='') {
  const url = new URL(`http://127.0.0.1:${port}/index/api/getMediaList`);
  url.search = new URLSearchParams({secret:'voglander-local-lab',app,...(stream ? {stream}: {})});
  const answer = await (await fetch(url,{signal:AbortSignal.timeout(3000)})).json();
  assert.equal(answer.code,0);
  return Boolean(answer.data?.length);
}
async function waitForRelease() {
  for(let i=0;i<240;i++){
    if (!await nodeHasStream(19082,'rtp',lease) && !await nodeHasStream(18082,'onvif-preview')) return;
    await new Promise(r=>setTimeout(r,250));
  }
  throw new Error('Both ZLMediaKit instances must release the stream');
}
try {
  await page.route('**/*', route => {
    const u = new URL(route.request().url());
    if (['http:','https:'].includes(u.protocol) && u.origin !== site && u.origin !== target && u.origin !== 'http://127.0.0.1:19082') return route.abort();
    return route.continue();
  });
  await page.goto(site+'/#/auth/login');
  await page.locator('input').first().fill('admin');
  await page.locator('input[type=password]').fill(env.LAB_PASSWORD || 'admin123');
  const login = page.waitForResponse(r=>r.url().endsWith('/auth/login')&&r.request().method()==='POST');
  await page.locator('input[type=password]').press('Enter');
  assert.ok((await (await login).json()).data?.accessToken);
  await page.waitForURL(u=>!u.hash.includes('/auth/login'));
  await page.getByText('设备管理',{exact:true}).first().waitFor();
  await page.getByText('登录成功',{exact:true}).waitFor({state:'hidden'});
  await page.goto(site+'/#/device/list');
  await page.getByRole('row').filter({hasText:deviceId}).waitFor();
  await page.getByText('详情',{exact:true}).filter({visible:true}).last().click();
  await page.getByText(new RegExp(channelId)).first().waitFor();
  await page.getByRole('button',{name:'实时点播',exact:true}).click();
  const frame = await page.waitForFunction(() => {
    const v=[...document.querySelectorAll('video')].find(v=>v.videoWidth>0&&v.getVideoPlaybackQuality().totalVideoFrames>8);
    return v && {width:v.videoWidth,height:v.videoHeight,frames:v.getVideoPlaybackQuality().totalVideoFrames};
  }, undefined, { timeout: 35_000 }).then(h=>h.jsonValue());
  assert.equal(frame.width,320);
  assert.equal(frame.height,180);
  assert.ok(await nodeHasStream(19082,'rtp',lease));
  assert.ok(await nodeHasStream(18082,'onvif-preview'));
  await page.screenshot({path:path.join(output,'upper-voglander-onvif-cascade.png')});
  const stop = page.waitForResponse(r=>r.url().endsWith('/live/stop') && r.request().method()==='POST');
  await page.keyboard.press('Escape');
  assert.equal((await (await stop).json()).code,0);
  await waitForRelease();
  const evidence={case:'upper Voglander production UI',mappedChannel:channelId,frame,upperStopped:true,lowerProxyReleased:true};
  await writeFile(path.join(output,'browser-result.json'),JSON.stringify(evidence,null,2)+'\n');
  console.log(JSON.stringify(evidence));
} finally {
  await browser.close();
  proxy.close();
}
