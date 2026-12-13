import { checkPluginMenu } from './plugin-menu.mjs';
import assert from 'node:assert/strict';
import { createServer, request } from 'node:http';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
const exec = promisify(execFile);
import { createReadStream, statSync } from 'node:fs';
import { mkdir, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { extname, join, resolve, sep } from 'node:path';

const root = resolve(process.env.VOG_FRONTEND_DIST);
const output = resolve(process.env.VOG_EVIDENCE);
const { chromium } = createRequire(join(process.env.VOG_PLAYWRIGHT, 'package.json'))('playwright-core');
const direct = 'http://127.0.0.1:18181';
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.json': 'application/json', '.woff2': 'font/woff2' };
await mkdir(output, { recursive: true });
const server = createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  if (url.pathname.startsWith('/api/')) {
    const upstream = request(direct + url.pathname.slice(4) + url.search, {
      method: req.method, headers: { ...req.headers, host: '127.0.0.1:18181' },
    }, (reply) => {
      res.writeHead(reply.statusCode, reply.headers);
      reply.pipe(res);
    });
    upstream.on('error', () => { if (!res.headersSent) res.writeHead(502); res.end(); });
    res.on('close', () => upstream.destroy());
    req.pipe(upstream);
    return;
  }
  let file = resolve(root, '.' + decodeURIComponent(url.pathname));
  if (file !== root && !file.startsWith(root + sep)) { res.writeHead(404).end(); return; }
  try { if (!statSync(file).isFile()) file = join(root, 'index.html'); }
  catch { file = join(root, 'index.html'); }
  res.setHeader('Content-Type', mime[extname(file)] ?? 'application/octet-stream');
  createReadStream(file).on('error', () => res.destroy()).pipe(res);
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const site = 'http://127.0.0.1:' + server.address().port;
let browser;
let token;
let deviceId;
const apiPath = '/api/v1/onvif';
const camera = 'ONVIF release candidate camera';
const checks = {};
const api = async (path, method = 'GET', body, status = 200) => {
  const r = await fetch(direct + path, {
    method, headers: { ...(token ? { Authorization: 'Bearer ' + token } : {}),
      ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(20_000),
  });
  assert.equal(r.status, status, method + ' ' + path);
  const j = await r.json();
  if (status === 200) assert.equal(j.code, 0, method + ' ' + path);
  return j.data;
};
const record = (key, value = true) => { checks[key] = value; console.log(key, JSON.stringify(value)); };
const response = (page, suffix, method) => page.waitForResponse(r =>
  new URL(r.url()).pathname.endsWith(suffix) && r.request().method() === method);
const video = async (page, width, height, rtc) => {
  await page.waitForFunction(({ width, height, rtc }) => [...document.querySelectorAll('video')].some(v =>
    v.videoWidth === width && v.videoHeight === height && v.getVideoPlaybackQuality().totalVideoFrames > 0 &&
    (v.srcObject instanceof MediaStream) === rtc
  ), { width, height, rtc }, { timeout: 35_000 });
};
const deviceArchive = async (page, apiRoot, screenshot, credentials, prepareReplay = async () => {}) => {
  const panel = page.getByRole('region', { name: '设备录像' });
  const button = name => panel.getByRole('button', { name, exact: true });
  const command = async (suffix, method, name) => {
    const [reply] = await Promise.all([response(page, apiRoot + suffix, method), button(name).click()]);
    const payload = await reply.json().catch(() => null);
    // Server messages here are fixed safe status text, not upstream URI, credentials or XML.
    assert.equal(reply.status(), 200, suffix + ' ' + (payload?.msg ?? ''));
    assert.equal(payload?.code, 0, suffix);
    return payload.data;
  };
  assert.deepEqual(await command('/capabilities', 'POST', '检查设备能力'),
    { recording: true, replay: true, search: true });
  const jobs = await command('/jobs', 'POST', '读取设备录像任务');
  assert.equal(jobs.length, 1);
  const started = await command('/jobs/mode', 'PUT', '启动录像任务');
  // SOAP accepts the mode change before the simulator's encoder has written media.
  // Poll the read-only device state; never resend the mutating start command.
  let state = started.state;
  const deadline = Date.now() + 10_000;
  while (state === 'Idle' && Date.now() < deadline) {
    await new Promise(resolve => setTimeout(resolve, 250));
    state = (await api(apiRoot + '/jobs/state', 'POST', { credentials, job: jobs[0].token })).state;
  }
  assert.equal(state, 'Active', 'the device must report active recording before archive checks');
  const minute = date => new Date(date).toISOString().slice(0, 16);
  const startTime = Date.now();
  const from = new Date(startTime - 60_000).toISOString();
  const to = new Date(startTime + 120_000).toISOString();
  assert.deepEqual(await api(apiRoot + '/search', 'POST', { credentials, from, to }), [],
    'an active recording is not yet a searchable archive');
  await new Promise(resolve => setTimeout(resolve, 3500));
  const stopped = await command('/jobs/mode', 'PUT', '停止录像任务');
  assert.equal(stopped.state, 'Idle');
  const window = panel.locator('input[type=datetime-local]');
  await window.nth(0).fill(minute(startTime - 60_000));
  await window.nth(1).fill(minute(startTime + 120_000));
  const clips = await command('/search', 'POST', '查询录像');
  assert.equal(clips.length, 1);
  const clip = clips[0];
  const outsideFrom = new Date(Date.parse(clip.earliest) - 60_000).toISOString();
  assert.deepEqual(await api(apiRoot + '/search', 'POST', {
    credentials, from: outsideFrom, to: clip.earliest,
  }), [], 'range touching the clip start is not an overlap');
  await prepareReplay();
  const preview = await command('/playback', 'POST', '打开归档');
  await panel.locator('video').waitFor();
  await page.waitForFunction(() => [...document.querySelectorAll('section[aria-label="设备录像"] video')]
    .some(v => v.videoWidth === 320 && v.videoHeight === 180 && v.getVideoPlaybackQuality().totalVideoFrames > 0));
  if (screenshot) await page.screenshot({ path: join(output, screenshot) });
  const unauthenticated = await fetch(direct + apiRoot + '/playback/' + preview.stream, { method: 'DELETE' });
  assert.equal(unauthenticated.status, 401);
  await command('/playback/' + preview.stream, 'DELETE', '停止回放');
  await panel.locator('video').waitFor({ state: 'detached' });
  return { archive: 'new device-side MP4', search: 'overlap and edge miss', decoded: '320x180 HTTP-FLV', stopped: true };
};

try {
  const anonymous = await fetch(direct + apiPath + '/devices');
  assert.equal(anonymous.status, 401);
  record('anonymousRejected', 401);
  browser = await chromium.launch({ executablePath: process.env.CHROME, args: [
    '--no-sandbox', '--allow-loopback-in-peer-connection',
    '--force-webrtc-ip-handling-policy=default_public_and_private_interfaces',
  ] });
  const page = await browser.newPage({ viewport: { width: 1440, height: 980 }, locale: 'zh-CN', timezoneId: 'UTC' });
  page.setDefaultTimeout(30_000);
  // This is a local-product acceptance run: external fonts/cover images must not stall navigation.
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    return (url.protocol === 'http:' || url.protocol === 'https:') && url.origin !== site
      ? route.abort('blockedbyclient') : route.continue();
  });
  const go = url => page.goto(url, { waitUntil: 'domcontentloaded' });
  page.on('pageerror', error => console.log('browser exception', error.name));
  page.on('response', res => { if (res.status() >= 400 && res.url().startsWith(site + '/api/')) console.log('api error', res.status(), new URL(res.url()).pathname); });
  await go(site + '/#/auth/login');
  await page.locator('input').first().fill('admin');
  await page.locator('input[type=password]').fill(process.env.LAB_PASSWORD);
  const [login] = await Promise.all([
    response(page, '/auth/login', 'POST'),
    page.locator('input[type=password]').press('Enter'),
  ]);
  const result = await login.json();
  token = result.data?.accessToken;
  assert.ok(token, 'authenticated real app session');
  record('authenticated');
  await page.waitForURL(url => !url.hash.includes('/auth/login'));
  if (process.env.ONVIF_E2E_PERSON === 'true') {
    const root = '/api/v1/synthetic-vision/tasks';
    assert.equal((await api(root + '/onvif-person/state')).enabled, true);
    if (!(await api('/api/v1/mediaNode/listEnabled')).length) {
      await api('/api/v1/mediaNode/insert', 'POST', {
        serverId: 'zlm-lab', name: '人形检测验收节点', host: 'http://127.0.0.1:18082',
        secret: 'voglander-local-lab', enabled: true, hookEnabled: true, weight: 1,
      });
    }
    for (const [port, name, expected] of [
      [38093, 'Synthetic person positive', 1],
      [38094, 'Synthetic person empty', 0],
    ]) {
      const added = await api(apiPath + '/devices', 'POST', {
        address: `http://127.0.0.1:${port}/onvif/device_service`, node: 'zlm-lab', name,
      });
      deviceId = added.id;
      await go('about:blank');
      await go(site + '/#/device/list');
      await page.getByRole('row').filter({ hasText: name }).getByText('选择媒体配置', { exact: true }).click();
      const panel = page.getByRole('region', { name: 'ONVIF 人形检测' });
      const [created] = await Promise.all([
        response(page, root, 'POST'),
        panel.getByRole('button', { name: '抓图检测一次' }).click(),
      ]);
      const task = (await created.json()).data?.id;
      assert.ok(task);
      let summary;
      for (let i = 0; i < 45; i++) {
        summary = await api(root + '/' + task);
        if (summary.lastExecutionId && summary.result?.hits !== undefined) break;
        await new Promise(resolve => setTimeout(resolve, 1000));
      }
      assert.equal(summary?.result?.hits, expected, JSON.stringify(summary));
      const events = await api(root + '/' + task + '/events');
      assert.equal(events.length, expected);
      if (expected) {
        assert.equal(events[0].detector, 'PERSON');
        assert.equal(events[0].deviceId, 'onvif-' + deviceId);
        assert.ok(events[0].box?.width > 0 && /^[a-f0-9]{32}\.jpg$/.test(events[0].still));
        await panel.getByText('查看进度和检测证据').click();
        await page.getByRole('region', { name: '命中证据' }).getByAltText('事件原始截图').waitFor();
        await page.waitForFunction(() => [...document.images].some(
          img => img.alt === '事件原始截图' && img.naturalWidth === 640 && img.naturalHeight === 640,
        ));
        await page.screenshot({ path: join(output, 'onvif-person-positive.png') });
      }
      record('onvifPerson' + (expected ? 'Hit' : 'Empty'), { hits: events.length, actualCamera: true });
      await api(apiPath + '/devices/' + deviceId, 'DELETE');
      deviceId = null;
    }
    if (process.env.ONVIF_E2E_LAB_PERSON === 'true') {
      const labPath = apiPath + '/lab/person';
      assert.equal((await api(labPath)).owned, false);
      const runs = await api(root);
      await go('about:blank');
      await go(site + '/#/protocol-lab/onvif');
      await page.getByRole('button', { name: '启动模拟设备' }).click();
      const panel = page.getByRole('region', { name: '模拟人形检测' });
      for (const [label, expect] of [['检测模拟主码流', 'HIT'], ['检测模拟辅码流', 'MISS']]) {
        const [scanned] = await Promise.all([
          response(page, labPath, 'POST'),
          panel.getByRole('button', { name: label }).click(),
        ]);
        const parsed = (await scanned.json()).data;
        assert.equal(scanned.status(), 200);
        assert.equal(parsed?.verdict, expect);
        assert.equal(parsed.still, undefined);
        if (expect === 'HIT') {
          assert.ok(parsed.box?.width > 0 && parsed.score >= 0.4);
          await panel.getByText('检测到人形', { exact: true }).waitFor();
          await page.screenshot({ path: join(output, 'onvif-lab-person.png') });
        }
      }
      await api(apiPath + '/lab/server', 'DELETE');
      assert.deepEqual(await api(apiPath + '/devices'), []);
      assert.equal((await api(root)).total, runs.total, 'Lab must not write business tasks');
      record('labPersonParityWithoutBusinessTasks', true);
    }
    await writeFile(join(output, 'person-result.json'), JSON.stringify({
      backend: process.env.VOG_BACKEND_SHA, frontend: process.env.VOG_FRONTEND_SHA, checks,
    }, null, 2));
  } else {
  const menus = await api('/system/menu/permissions');
  const flatten = (items) => items.flatMap(menu => [menu, ...flatten(menu.children ?? [])]);
  const indexed = new Map(flatten(menus).map(menu => [menu.path, menu]));
  assert.ok(menus.find(menu => menu.path === '/device')?.children?.some(item => item.path === '/media/onvif'),
    'ONVIF Devices belongs to Device Management');
  assert.ok(!menus.find(menu => menu.path === '/media')?.children?.some(item => item.path === '/media/onvif'),
    'ONVIF Devices must not be duplicated under Media');
  assert.ok(menus.find(menu => menu.path === '/protocol-lab')?.children?.some(item => item.path === '/protocol-lab/onvif'),
    'ONVIF Lab stays under Protocol Lab');
  const visionGroup = menus.find(menu => menu.path === '/vision-operations');
  assert.ok(visionGroup, 'Vision and Map menu group exists');
  const deviceMapEntry = page.getByText('设备地图', { exact: true }).filter({ visible: true });
  if (!(await deviceMapEntry.isVisible())) {
    await page.getByText('视觉与地图', { exact: true }).filter({ visible: true }).click();
  }
  for (const [route, title] of [
    ['/device-map', '设备地图'],
    ['/synthetic-vision/online', '在线检索'],
    ['/synthetic-vision/offline', '离线检索'],
    ['/synthetic-vision/tasks', '视觉任务'],
    ['/synthetic-vision/face-route', '天眼演练'],
  ]) {
    assert.ok(visionGroup.children?.some(item => item.path === route), route + ' belongs to Vision and Map');
    assert.equal(indexed.get(route)?.meta?.badge, '未启用', route);
    await page.getByText(title, { exact: true }).filter({ visible: true }).waitFor({ state: 'visible' });
  }
  checkPluginMenu(menus);
  await page.getByText('插件管理', { exact: true }).filter({ visible: true }).click();
  await page.waitForURL(url => url.hash === '#/synthetic-vision/plugins');
  const pluginSwitch = page.getByRole('switch', { name: '启用分析插件' });
  await pluginSwitch.waitFor();
  assert.equal(await pluginSwitch.isDisabled(), true, 'unconfigured plugin cannot be started');
  await page.locator('.ant-descriptions').getByText('未启用', { exact: true }).waitFor();
  record('adminCanInspectDisabledPlugin');
  for (const path of ['/api/v1/device-map', '/api/v1/synthetic-vision/status']) {
    const disabled = await fetch(direct + path, { headers: { Authorization: 'Bearer ' + token } });
    const contentType = disabled.headers.get('content-type') ?? '';
    const envelope = contentType.includes('application/json') ? await disabled.json() : null;
    // Spring's global exception advice can wrap an unregistered route in a nonzero AjaxResult.
    assert.ok(disabled.status === 404 || (disabled.status === 200 &&
      typeof envelope?.code === 'number' && envelope.code !== 0 && envelope.data == null),
      path + ' must not return an enabled service response');
    record('disabledService', { path, status: disabled.status, code: envelope?.code });
  }
  await page.screenshot({ path: join(output, 'fresh-admin-menu.png') });
  record('freshAdminSeesOptionalMenusWithoutEnablingServices');
  const nodes = await api('/api/v1/mediaNode/listEnabled');
  if (!nodes.length) await api('/api/v1/mediaNode/insert', 'POST', {
    serverId: 'zlm-lab', name: '本机闭环验收', host: 'http://127.0.0.1:18082',
    secret: 'voglander-local-lab', enabled: true, hookEnabled: true, weight: 1,
  });
  const sidebarEntry = page.getByText(/^ONVIF(?:设备列表| 设备)$/).filter({ visible: true });
  if (!(await sidebarEntry.isVisible())) await page.getByText('设备管理', { exact: true }).first().click();
  await sidebarEntry.click();
  await page.waitForURL(url => url.hash === '#/media/onvif');
  await page.getByRole('tab', { name: /^待确认/ }).waitFor();
  await page.getByRole('button', { name: '手动添加', exact: true }).waitFor();
  await page.getByText(/加载菜单中/).waitFor({ state: 'hidden' });
  await page.getByText('登录成功', { exact: true }).waitFor({ state: 'hidden' });
  await page.screenshot({ path: join(output, 'onvif-device-management-menu.png') });
  record('onvifDevicesUnderDeviceManagement');

  await go(site + '/#/protocol-lab/onvif');
  await page.getByText('Server · 模拟摄像头', { exact: true }).waitFor();
  const started = response(page, apiPath + '/lab/server', 'POST');
  await page.getByText('启动模拟设备', { exact: true }).click();
  const simulator = (await (await started).json()).data;
  assert.ok(simulator?.running && simulator?.owned);
  await page.getByText('使用模拟设备地址', { exact: true }).click();
  const client = response(page, apiPath + '/lab/client', 'POST');
  await page.getByText('运行 Client 验证', { exact: true }).click();
  const clientResult = (await (await client).json()).data;
  assert.equal(clientResult?.profiles, 2);
  assert.equal(clientResult?.streamResolved, true);
  await page.getByText('GetStreamUri', { exact: true }).first().waitFor();
  const [labControls] = await Promise.all([
    response(page, apiPath + '/lab/client/verify-controls', 'POST'),
    page.getByRole('button', { name: '验证云台、预置位与事件' }).click(),
  ]);
  assert.deepEqual((await labControls.json()).data, {
    presetLifecycle: true, ptzMovementAndStop: true, pullPointLifecycle: true,
  });
  await page.getByRole('list', { name: '设备控制验收结果' }).waitFor();
  await page.screenshot({ path: join(output, 'onvif-lab-control-parity.png') });
  assert.deepEqual(await api(apiPath + '/devices'), []);
  record('labControlParityWithoutEnrollment', true);
  const labPreview = page.getByRole('region', { name: '模拟码流验收' });
  await labPreview.getByRole('button', { name: '预览模拟主码流' }).click();
  await video(page, 640, 360, false);
  await labPreview.locator('.ant-select').click();
  await page.getByText('WebRTC', { exact: true }).last().click();
  await video(page, 640, 360, true);
  await labPreview.getByRole('button', { name: '预览模拟辅码流' }).click();
  await video(page, 320, 180, true);
  await page.screenshot({ path: join(output, 'onvif-lab-streams.png') });
  await labPreview.getByRole('button', { name: '停止模拟预览' }).click();
  await labPreview.locator('video').waitFor({ state: 'detached' });
  assert.deepEqual(await api(apiPath + '/devices'), []);
  record('labPreviewParityWithoutEnrollment', { main: '640x360 FLV/WebRTC', sub: '320x180 WebRTC' });
  if (process.env.ONVIF_E2E_LAB_CLOUD === 'true') {
    const recording = page.getByRole('region', { name: '验收云端录制和回放' });
    const path = apiPath + '/lab/cloud-recording';
    const [started] = await Promise.all([
      response(page, path + '/start', 'POST'),
      recording.getByRole('button', { name: '开始云端录制' }).click(),
    ]);
    assert.equal((await started.json()).data?.recording, true);
    await new Promise(resolve => setTimeout(resolve, 4500));
    const [stopped] = await Promise.all([
      response(page, path + '/stop', 'POST'),
      recording.getByRole('button', { name: '停止云端录制' }).click(),
    ]);
    assert.equal((await stopped.json()).data?.recording, false);
    const canPlay = recording.getByRole('button', { name: /^播\s*放$/ }).first();
    for (let i = 0; i < 10 && !(await canPlay.isVisible()); i++) {
      await recording.getByRole('button', { name: '查询云录像' }).click();
      await new Promise(resolve => setTimeout(resolve, 500));
    }
    await canPlay.click();
    await video(page, 640, 360, false);
    await page.screenshot({ path: join(output, 'onvif-lab-cloud-recording.png') });
    assert.deepEqual(await api(apiPath + '/devices'), []);
    record('labCloudRecordAndDecodeWithoutEnrollment', '640x360');
  }


  if (process.env.ONVIF_E2E_NATIVE_ARCHIVE === 'true') {
    record('labNativeDeviceArchiveWithoutEnrollment', await deviceArchive(page, apiPath + '/lab/device-recording',
      'onvif-lab-device-recording.png', {}));
    assert.deepEqual(await api(apiPath + '/devices'), []);
  }
  const title = page.getByText('Server · 模拟摄像头', { exact: true });
  await title.evaluate(node => node.setAttribute('data-e2e-font-sample', ''));
  await page.evaluate(() => document.fonts.ready.then(() => undefined));
  const cdp = await page.context().newCDPSession(page);
  try {
    await cdp.send('DOM.enable');
    await cdp.send('CSS.enable');
    const { root: document } = await cdp.send('DOM.getDocument');
    const { nodeId } = await cdp.send('DOM.querySelector', { nodeId: document.nodeId, selector: '[data-e2e-font-sample]' });
    assert.ok(nodeId, 'visible CJK sample');
    const { fonts } = await cdp.send('CSS.getPlatformFontsForNode', { nodeId });
    assert.ok(fonts.some(font => /Noto Sans CJK/.test(font.familyName) && font.glyphCount >= 5),
      'Chromium must render the five CJK glyphs with a real CJK font');
    record('cjkScreenshotFont', fonts.map(({ familyName, glyphCount }) => ({ familyName, glyphCount })));
  } finally {
    await cdp.detach();
  }
  await page.screenshot({ path: join(output, 'onvif-lab.png') });
  record('labSseAndIsolation');
  await go(site + '/#/media/onvif');
  await page.getByRole('button', { name: '手动添加', exact: true }).click();
  const dialog = page.getByRole('dialog');
  await dialog.locator('input:not([role=combobox])').nth(0).fill(camera);
  await dialog.getByPlaceholder('http://192.168.20.10/onvif/device_service').fill(simulator.endpoint);
  const add = response(page, apiPath + '/devices', 'POST');
  await dialog.locator('.ant-modal-footer .ant-btn-primary').click();
  const added = (await (await add).json()).data;
  deviceId = added?.id;
  assert.ok(deviceId, 'camera added through the form');
  await api(apiPath + '/devices', 'POST', { address: simulator.endpoint, node: 'zlm-lab', name: 'Duplicate' }, 409);
  await go(site + '/#/device/list');
  const row = page.getByRole('row').filter({ hasText: camera });
  await row.waitFor();
  await row.getByText('选择媒体配置', { exact: true }).click();
  await page.getByText('读取设备与媒体配置', { exact: true }).click();
  const profiles = page.locator('.ant-select').filter({ hasText: /Main.*640/ }).last();
  await profiles.waitFor();
  record('enrolledAndOpenedFromUnifiedDevices');
  const [checked] = await Promise.all([
    response(page, '/presence/probe', 'POST'),
    page.getByText('检测连通性', { exact: true }).click(),
  ]);
  assert.equal(checked.status(), 200);
  const presence = (await checked.json()).data;
  assert.equal(presence.state, 'online');
  assert.ok(presence.lastSeenAt);
  record('onvifDeviceInformationProbe', presence.state);
  const ptzPanel = page.locator('section').filter({ has: page.getByRole('heading', { name: '云台与预置点' }) }).last();
  const ptzApi = apiPath + '/devices/' + deviceId + '/ptz';
  const [ptzCheck] = await Promise.all([
    response(page, ptzApi + '/status', 'POST'),
    ptzPanel.getByRole('button', { name: '检查云台能力' }).click(),
  ]);
  assert.equal(ptzCheck.status(), 200);
  const initial = (await ptzCheck.json()).data;
  assert.ok(initial?.position);
  const profile = ptzCheck.request().postDataJSON().profile;
  const ptzBody = { profile, credentials: {} };
  const presetName = 'Release acceptance preset';
  await ptzPanel.getByPlaceholder('新预置点名称').fill(presetName);
  const [saved] = await Promise.all([
    response(page, ptzApi + '/presets/set', 'POST'),
    ptzPanel.getByRole('button', { name: '保存当前位置' }).click(),
  ]);
  assert.equal(saved.status(), 200);
  assert.ok((await saved.json()).data?.token);
  const preset = ptzPanel.locator('li').filter({ hasText: presetName });
  await preset.waitFor();
  const [moving] = await Promise.all([
    response(page, ptzApi + '/move', 'POST'),
    ptzPanel.getByRole('button', { name: '右', exact: true }).click(),
  ]);
  assert.equal(moving.status(), 200);
  const [stopped] = await Promise.all([
    response(page, ptzApi + '/stop', 'POST'),
    ptzPanel.getByRole('button', { name: /^停\s*止$/ }).click(),
  ]);
  assert.equal(stopped.status(), 200);
  const afterStop = await api(ptzApi + '/status', 'POST', ptzBody);
  assert.equal(afterStop.panTiltState, 'IDLE');
  assert.ok(afterStop.position.pan > initial.position.pan, 'verified camera moved to the right');
  const [recalled] = await Promise.all([
    response(page, ptzApi + '/presets/goto', 'POST'),
    preset.getByRole('button', { name: /^调\s*用$/ }).click(),
  ]);
  assert.equal(recalled.status(), 200);
  const afterRecall = await api(ptzApi + '/status', 'POST', ptzBody);
  assert.equal(afterRecall.position.pan, initial.position.pan);
  await preset.getByRole('button', { name: /^删\s*除$/ }).click();
  const [deletedPreset] = await Promise.all([
    response(page, ptzApi + '/presets/remove', 'POST'),
    page.locator('.ant-popconfirm:visible').getByRole('button').last().click(),
  ]);
  assert.equal(deletedPreset.status(), 200);
  await preset.waitFor({ state: 'detached' });
  record('ptzMovementStopAndPresetLifecycle', true);
  await page.screenshot({ path: join(output, 'onvif-ptz.png') });

  const eventsPanel = page.locator('.ant-card').filter({ hasText: 'ONVIF 设备事件' }).last();
  const eventApi = apiPath + '/devices/' + deviceId + '/events';
  for (const [operation, label, expected] of [
    ['subscribe', /^订\s*阅$/, 'ACTIVE'],
    ['pull', /^接收事件$/, 'ACTIVE'],
    ['renew', /^续\s*订$/, 'ACTIVE'],
    ['unsubscribe', /^退\s*订$/, 'CLOSED'],
  ]) {
    const [observed] = await Promise.all([
      response(page, eventApi + '/' + operation, 'POST'),
      eventsPanel.getByRole('button', { name: label }).click(),
    ]);
    assert.equal(observed.status(), 200);
    const value = (await observed.json()).data;
    assert.equal(value?.status, expected);
    if (operation === 'pull') {
      assert.ok(value.notices?.some(n => n.data?.IsMotion === 'true'));
      await eventsPanel.getByText('IsMotion：', { exact: true }).first().waitFor();
      await page.screenshot({ path: join(output, 'onvif-pullpoint.png') });
    }
  }
  record('pullPointWithActualNotificationsAndRelease');


  const mainStart = response(page, '/preview', 'POST');
  await page.getByText('开始预览', { exact: true }).click();
  const main = (await (await mainStart).json()).data;
  assert.equal(main?.app, 'onvif-preview');
  await video(page, 640, 360, false);
  await page.screenshot({ path: join(output, 'onvif-main-flv.png') });
  record('mainFlv', '640x360');
  await page.locator('.ant-select').filter({ hasText: 'HTTP-FLV' }).last().click();
  await page.getByText('WebRTC', { exact: true }).last().click();
  await video(page, 640, 360, true);
  await page.screenshot({ path: join(output, 'onvif-main-webrtc.png') });
  record('mainWebrtc', '640x360');
  const oldRelease = response(page, '/preview/' + main.stream, 'DELETE');
  await profiles.click();
  await page.getByText(/Sub.*320/).last().click();
  assert.equal((await oldRelease).status(), 200);
  const subStart = response(page, '/preview', 'POST');
  await page.getByText('开始预览', { exact: true }).click();
  const sub = (await (await subStart).json()).data;
  assert.ok(sub?.stream && sub.stream !== main.stream);
  await page.locator('.ant-select').filter({ hasText: 'WebRTC' }).last().click();
  await page.getByText('HTTP-FLV', { exact: true }).last().click();
  await video(page, 320, 180, false);
  await page.screenshot({ path: join(output, 'onvif-sub-flv.png') });
  record('subFlv', '320x180');
  const [subRelease] = await Promise.all([
    response(page, '/preview/' + sub.stream, 'DELETE'),
    page.locator('.ant-drawer-close:visible').last().click(),
  ]);
  assert.equal(subRelease.status(), 200);
  await page.locator('.ant-drawer-mask:visible').waitFor({ state: 'hidden' });
  const mediaUrl = (stream) => 'http://127.0.0.1:18082/index/api/getMediaList?' + new URLSearchParams({
    secret: 'voglander-local-lab', app: 'onvif-preview', stream,
  });
  for (const stream of [main.stream, sub.stream]) {
    for (let i = 0; i < 30; i++) {
      const j = await (await fetch(mediaUrl(stream), { signal: AbortSignal.timeout(3000) })).json();
      assert.equal(j.code, 0);
      if (!j.data?.length) break;
      assert.ok(i < 29, 'ZLM still holds the released preview');
      await new Promise(resolve => setTimeout(resolve, 300));
    }
  }
  record('bothMediaLeasesReleased');
  // Delete through the product management page, not behind an already-open grid.
  await go(site + '/#/media/onvif');
  const listed = page.getByRole('row').filter({ hasText: camera });
  await listed.getByText('删除', { exact: true }).click();
  await page.getByText('从平台移除此设备？不会修改摄像头配置。', { exact: true }).waitFor();
  const [deleted] = await Promise.all([
    response(page, apiPath + '/devices/' + deviceId, 'DELETE'),
    page.locator('.ant-popconfirm').getByRole('button').last().click(),
  ]);
  assert.equal(deleted.status(), 200);
  deviceId = null;
  assert.deepEqual(await api(apiPath + '/devices'), []);
  await listed.waitFor({ state: 'detached' });
  await go('about:blank');
  const [freshCatalog] = await Promise.all([
    response(page, '/api/v1/device/getPage', 'POST'),
    go(site + '/#/device/list'),
  ]);
  assert.equal(freshCatalog.status(), 200);
  assert.equal(JSON.stringify((await freshCatalog.json()).data).includes(camera), false);
  await page.getByRole('row').filter({ hasText: camera }).waitFor({ state: 'hidden' });
  await api(apiPath + '/lab/server', 'DELETE');
  assert.equal((await api(apiPath + '/lab/server')).running, false);
  record('enrollmentAndSimulatorCleaned');
  if (process.env.ONVIF_E2E_PASSWORD) {
    const credentialRoot = apiPath + '/credential-discovery';
    const candidateName = 'Credential acceptance camera';
    await api('/api/v1/mediaNode/insert', 'POST', {
      serverId: 'credential-fixture', name: 'Credential discovery fixture',
      host: 'http://127.0.0.1:38092', secret: 'local-credential-discovery', enabled: true, hookEnabled: false, weight: 1,
    });
    await go(site + '/#/media/onvif');
    await page.getByText('发现凭据规则', { exact: true }).first().click();
    await page.getByText('新增规则', { exact: true }).click();
    const ruleForm = page.getByRole('dialog').filter({ hasText: '规则名称' }).last();
    const field = (panel, label, selector = 'input') =>
      panel.locator('.ant-form-item').filter({ hasText: label }).locator(selector).last();
    await field(ruleForm, '规则名称').fill('Loopback camera credentials');
    await field(ruleForm, '媒体节点', '.ant-select').click();
    await page.getByText('Credential discovery fixture', { exact: true }).last().click();
    await field(ruleForm, 'IPv4 网段').fill('127.0.0.1/32');
    await field(ruleForm, '设备账号').fill('synthetic-rule-user');
    await field(ruleForm, '设备密码').fill(process.env.ONVIF_E2E_PASSWORD);
    const [savedRule] = await Promise.all([
      response(page, credentialRoot + '/rules', 'POST'),
      ruleForm.locator('.ant-modal-footer .ant-btn-primary').click(),
    ]);
    assert.equal(savedRule.status(), 200);
    const storedRule = (await savedRule.json()).data;
    assert.ok(storedRule?.id);
    const ruleView = JSON.stringify(await api(credentialRoot + '/rules'));
    assert.ok(!ruleView.includes(process.env.ONVIF_E2E_PASSWORD) && !ruleView.includes('synthetic-rule-user'));
    const ruleModal = page.getByRole('dialog').filter({ hasText: 'Loopback camera credentials' });
    await ruleModal.locator('.ant-modal-close').click();
    await page.getByRole('tab', { name: /^待确认/ }).click();
    const drawer = page.locator('.ant-card').filter({ hasText: '扫描并验证已确认设备' }).last();
    await drawer.locator('.ant-select').first().click();
    await page.getByText('Credential discovery fixture', { exact: true }).last().click();
    const [firstScan] = await Promise.all([
      response(page, credentialRoot + '/scan', 'POST'),
      drawer.getByText('扫描并验证已确认设备', { exact: true }).click(),
    ]);
    const firstCandidate = (await firstScan.json()).data?.find(row => row.name === candidateName);
    assert.equal(firstCandidate?.state, 'pending');
    assert.equal(firstCandidate?.info, null);
    assert.deepEqual(await api(apiPath + '/devices'), []);
    const pending = page.getByRole('row').filter({ hasText: candidateName });
    await pending.getByText('确认设备并验证', { exact: true }).click();
    const confirmation = page.getByRole('dialog').filter({ hasText: '本操作仅使用这条规则验证一次' });
    await field(confirmation, '发现凭据规则', '.ant-select').click();
    await page.getByText(/Loopback camera credentials/).last().click();
    const [accepted] = await Promise.all([
      response(page, credentialRoot + '/confirm', 'POST'),
      confirmation.locator('.ant-modal-footer .ant-btn-primary').click(),
    ]);
    assert.equal(accepted.status(), 200);
    const found = (await accepted.json()).data;
    assert.equal(found?.info?.profiles?.length, 2);
    deviceId = found?.camera?.id;
    assert.ok(deviceId);
    const [rescan] = await Promise.all([
      response(page, credentialRoot + '/scan', 'POST'),
      drawer.getByText('扫描并验证已确认设备', { exact: true }).click(),
    ]);
    const verified = (await rescan.json()).data?.find(row => row.name === candidateName);
    assert.equal(verified?.state, 'verified');
    assert.equal(verified?.info?.serial, found.info.serial);
    await pending.getByText('已验证', { exact: true }).waitFor();
    await page.screenshot({ path: join(output, 'onvif-credentials-verified.png') });
    record('credentialRuleAcceptance', { initial: 'pending', afterApproval: 'verified', profiles: verified.info.profiles.length });
    await api(apiPath + '/devices/' + deviceId, 'DELETE');
    deviceId = null;
    await api(credentialRoot + '/rules/' + storedRule.id, 'DELETE');
  }
  if (process.env.ONVIF_E2E_NATIVE_ARCHIVE === 'true') {
    const name = 'Synthetic native recording camera';
    const camera = await api(apiPath + '/devices', 'POST', {
      address: 'http://127.0.0.1:38096/onvif/device_service', node: 'zlm-lab', name,
    });
    deviceId = camera.id;
    await go('about:blank');
    await go(site + '/#/device/list');
    await page.getByRole('row').filter({ hasText: name }).getByText('选择媒体配置', { exact: true }).click();
    const drawer = page.locator('.ant-drawer-content:visible');
    const credentials = { username: 'synthetic-rule-user', password: process.env.ONVIF_E2E_PASSWORD };
    await drawer.locator('input:not([type=password])').first().fill(credentials.username);
    await drawer.locator('input[type=password]').fill(credentials.password);
    await drawer.getByText('读取设备与媒体配置', { exact: true }).click();
    record('productNativeDeviceArchive', await deviceArchive(page, apiPath + '/devices/' + deviceId + '/recordings',
      'onvif-device-recording.png', credentials, async () => {
        await exec('docker', ['compose', 'exec', '-T', '-d', 'voglander', 'ffmpeg', '-nostdin', '-v', 'error',
          '-re', '-stream_loop', '-1', '-i', '/onvif-native-archive/product-fixture/onvif-device-archive.mp4',
          '-an', '-c:v', 'copy', '-f', 'flv', 'rtmp://127.0.0.1:11935/onvif-device-fixture/archive']);
        const url = new URL('http://127.0.0.1:18082/index/api/isMediaOnline');
        url.search = new URLSearchParams({ secret: 'voglander-local-lab', schema: 'rtsp', vhost: '__defaultVhost__',
          app: 'onvif-device-fixture', stream: 'archive' });
        let online = false;
        for (let attempt = 0; attempt < 20 && !online; attempt++) {
          const reply = await fetch(url, { signal: AbortSignal.timeout(5000) });
          online = (await reply.json()).online === true;
          if (!online) await new Promise(resolve => setTimeout(resolve, 250));
        }
        assert.ok(online, 'independent device archive RTSP registered from the finalized file');
      }));
    await api(apiPath + '/devices/' + deviceId, 'DELETE');
    deviceId = null;
  }
  if (process.env.ONVIF_E2E_CLOUD_RECORDING === 'true') {
    await api('/api/v1/mediaNode/insert', 'POST', {
      serverId: 'zlm-product', name: 'ONVIF archive verification',
      host: 'http://127.0.0.1:18082', secret: 'voglander-local-lab', enabled: true, hookEnabled: true, weight: 1,
    });
    const recordedCamera = 'Synthetic cloud recording camera';
    const camera = await api(apiPath + '/devices', 'POST', {
      address: 'http://127.0.0.1:38091/onvif/device_service', node: 'zlm-product', name: recordedCamera,
    });
    deviceId = camera.id;
    await go('about:blank');
    await go(site + '/#/device/list');
    await page.getByRole('row').filter({ hasText: recordedCamera }).getByText('选择媒体配置', { exact: true }).click();
    const detail = page.locator('.ant-drawer-content:visible');
    await detail.locator('input:not([type=password])').first().fill('synthetic-rule-user');
    await detail.locator('input[type=password]').fill(process.env.ONVIF_E2E_PASSWORD);
    await detail.getByText('读取设备与媒体配置', { exact: true }).click();
    const panel = page.getByRole('region', { name: '云端录像' });
    const path = apiPath + '/devices/' + deviceId + '/cloud-recording';
    const [started] = await Promise.all([
      response(page, path + '/start', 'POST'),
      panel.getByRole('button', { name: '开始云端录制' }).click(),
    ]);
    assert.equal(started.status(), 200);
    assert.equal((await started.json()).data?.recording, true);
    await panel.getByText('录制中', { exact: true }).waitFor();
    await new Promise(resolve => setTimeout(resolve, 4500));
    const [stopped] = await Promise.all([
      response(page, path + '/stop', 'POST'),
      panel.getByRole('button', { name: '停止云端录制' }).click(),
    ]);
    assert.equal(stopped.status(), 200);
    assert.equal((await stopped.json()).data?.recording, false);
    let actualClips;
    for (let attempt = 0; attempt < 10; attempt++) {
      const [listed] = await Promise.all([
        response(page, path + '/timeline', 'GET'),
        panel.getByRole('button', { name: '查询云录像' }).click(),
      ]);
      assert.equal(listed.status(), 200);
      const timeline = await listed.json();
      assert.equal(timeline.code, 0, 'product cloud recording timeline query');
      assert.ok(Array.isArray(timeline.data?.segments), 'cloud timeline returns a segment array');
      actualClips = timeline.data.segments;
      if (actualClips?.length) break;
      await new Promise(resolve => setTimeout(resolve, 500));
    }
    assert.ok(actualClips?.length, 'ZLM finalized at least one fresh clip');
    await panel.getByRole('button', { name: /^播\s*放$/ }).first().click();
    await video(page, 640, 360, false);
    await page.screenshot({ path: join(output, 'onvif-cloud-recording.png') });
    record('onvifCloudRecordStartStopQueryAndDecode', { clips: actualClips.length, decoded: '640x360' });
    await api(apiPath + '/devices/' + deviceId, 'DELETE');
    deviceId = null;
  }
  await writeFile(join(output, 'result.json'), JSON.stringify({
    backend: process.env.VOG_BACKEND_SHA, frontend: process.env.VOG_FRONTEND_SHA, checks,
  }, null, 2));
  }
} finally {
  if (deviceId) await api(apiPath + '/devices/' + deviceId, 'DELETE').catch(() => {});
  if (token) await api(apiPath + '/lab/server', 'DELETE').catch(() => {});
  await browser?.close();
  server.closeAllConnections();
  await new Promise(resolve => server.close(resolve));
}
