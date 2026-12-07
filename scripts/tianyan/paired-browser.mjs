import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

// Playwright is caller-supplied; this module never installs a browser, fetches a package, or uses a real tenant.
export async function runBrowser({ fixture, playwrightModule, loopback, assert }) {
  const env = process.env;
  const app = new URL(env.TY_BROWSER_ORIGIN ?? '');
  assert(loopback(app) && app.pathname === '/' && !app.search && !app.hash, 'TY_BROWSER_ORIGIN requires a loopback origin');
  assert(env.TY_BROWSER_USER && env.TY_BROWSER_PASSWORD, 'browser lab login required');
  assert(env.TY_BROWSER_EXECUTABLE, 'pin Chromium executable with TY_BROWSER_EXECUTABLE');
  assert(playwrightModule.startsWith('/'), 'TY_BROWSER_MODULE must be the installed absolute Playwright entry path');
  const pkg = await import(pathToFileURL(playwrightModule).href);
  const chromium = pkg.chromium ?? pkg.default?.chromium;
  assert(chromium, 'Chromium runner missing');
  const art = resolve(env.TY_BROWSER_ARTIFACTS ?? '/tmp/tianyan-v11-browser');
  await mkdir(art, { recursive: true });
  const verifyControls = env.TY_VERIFY_WORKBENCH_CONTROLS === '1';
  const browser = await chromium.launch({ executablePath: env.TY_BROWSER_EXECUTABLE, headless: true,
    args: [...(env.TY_BROWSER_NO_SANDBOX === '1' ? ['--no-sandbox'] : []),
      ...(verifyControls ? ['--disable-webgl'] : [])] });
  const context = await browser.newContext({ viewport: { width: 1440, height: 920 }, serviceWorkers: 'block' });
  // There must be no real footage, map credentials, third-party traffic or uncontrolled redirects in this deterministic run.
  await context.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    if (loopback(url) || ['blob:', 'data:'].includes(url.protocol)) await route.continue();
    else await route.abort();
  });
  const page = await context.newPage();
  page.setDefaultTimeout(Number(env.TY_BROWSER_TIMEOUT_MS ?? 50000));
  const control = name => page.getByTestId('tianyan-' + name);
  const input = (name, fallback) => page.locator(env[name] ?? fallback).first();
  let inTask = false;
  let stage = 'login';
  try {
    await page.goto(new URL(env.TY_BROWSER_LOGIN_PATH ?? '/auth/login', app).href, { waitUntil: 'domcontentloaded' });
    await input('TY_BROWSER_LOGIN_USER_SELECTOR', 'input[autocomplete="username"], input[name="username"], input[placeholder*="账号"], input[placeholder*="用户名"], input[type="text"]').fill(env.TY_BROWSER_USER);
    await input('TY_BROWSER_LOGIN_PASSWORD_SELECTOR', 'input[type="password"]').fill(env.TY_BROWSER_PASSWORD);
    const loginResponse = page.waitForResponse(r => new URL(r.url()).pathname.endsWith('/auth/login') && r.request().method() === 'POST');
    if (env.TY_BROWSER_LOGIN_SUBMIT_SELECTOR) await input('TY_BROWSER_LOGIN_SUBMIT_SELECTOR', 'button[type="submit"]').click();
    else await input('TY_BROWSER_LOGIN_PASSWORD_SELECTOR', 'input[type="password"]').press('Enter');
    const token = (await (await loginResponse).json())?.data?.accessToken;
    assert(typeof token === 'string' && token.length > 0, 'real platform login did not issue a token');
    await page.waitForURL(url => !url.pathname.includes('/auth/login') && !url.hash.includes('/auth/login'), { waitUntil: 'domcontentloaded' });
    stage = 'workbench-route';
    await page.goto(new URL(env.TY_BROWSER_TY_PATH ?? '/tianyan', app).href, { waitUntil: 'domcontentloaded' });
    stage = 'region-picker';
    if (env.TY_CHECK_MAP_FOCUS === '1') {
      await page.getByRole('button', { name: '返回平台', exact: true }).waitFor();
      assert(!(await page.locator('header').evaluateAll(rows => rows.some(e => e.getBoundingClientRect().height > 10))),
        'Tianyan still shows the platform header');
    }
    if (verifyControls) {
      stage = 'offline-layer-degradation';
      await page.getByText('底图未配置或暂不可用', { exact: true }).waitFor();
      await page.getByRole('button', { name: '图层', exact: true }).click();
      const layers = page.getByRole('region', { name: '地图图层' });
      const dark = layers.getByRole('button', { name: '深色', exact: true });
      assert(await dark.isDisabled(), 'dark layer must be disabled when WebGL is unavailable');
      await layers.getByRole('status').filter({ hasText: '深色需要 WebGL' }).waitFor();
      for (const label of ['卫星', '标准']) {
        const button = layers.getByRole('button', { name: label, exact: true });
        await button.click();
        assert(await button.getAttribute('aria-pressed') === 'true', 'layer control did not change');
      }
      await page.keyboard.press('Escape');
      await layers.waitFor({ state: 'hidden' });
      stage = 'recent-cards';
      const cards = page.getByRole('region', { name: '机位抓拍' }).getByRole('button');
      await cards.nth(2).waitFor();
      assert(await cards.count() <= 5, 'default view overfills recent cards');
      stage = 'keyboard-search';
      await page.keyboard.press('/');
      const keyword = page.getByRole('searchbox', { name: '关键词', exact: true });
      await keyword.waitFor();
      await page.waitForFunction(() => document.activeElement?.id === 'ty-search');
      const filterResponse = page.waitForResponse(r => {
        const url = new URL(r.url());
        return url.pathname.endsWith('/events') && url.searchParams.get('q') === '合成';
      });
      await keyword.fill('合成');
      const payload = await (await filterResponse).json();
      assert(payload?.data?.items?.length > 0, 'real search did not return seeded synthetic catalogue events');
      await page.screenshot({ path: resolve(art, 'keyboard-search-1440.png') });
      await keyword.press('Escape');
      await keyword.waitFor({ state: 'hidden' });
      stage = 'region-picker';
    }
    if (env.TY_FULL_REGION_CATALOG === '1') {
      stage = 'full-catalog-browser';
      const filter = page.getByRole('searchbox', { name: '筛选本级行政区' });
      const cases = [
        ['110000', '', '110101', '东城区'],
        ['460000', '', '469001', '五指山市'],
        ['650000', '', '659001', '石河子市'],
        ['440000', '440100', '440106', '天河区'],
      ];
      for (const [root, parent, code, term] of cases) {
        await control('region-open').click();
        await control('region-' + root).click();
        if (parent) await control('region-' + parent).click();
        const response=page.waitForResponse(r=>{
          const u=new URL(r.url());
          return u.pathname.endsWith('/regions')&&u.searchParams.get('q')===term;
        });
        await filter.fill(term);
        await response;
        const row=control('region-' + code);
        await row.waitFor();
        assert((await row.innerText()).includes(term),'district label mismatch');
        if (code==='469001') await page.screenshot({path:resolve(art,'hainan-province-administered-district.png')});
        await filter.press('Escape');
        await filter.waitFor({state:'hidden'});
      }
    }
    await control('region-open').click();
    const province = env.TY_BROWSER_PROVINCE_CODE ?? '440000';
    await control('region-' + province).click();
    await control('region-' + (env.TY_REGION_CODE ?? fixture.regionCode)).click();
    await control('region-apply').click();
    if (verifyControls) {
      stage = 'neighbor-lock';
      const lock = control('neighbor-lock');
      await lock.click();
      assert(await lock.getAttribute('aria-pressed') === 'true', 'region lock did not engage');
      await lock.click();
      assert(await lock.getAttribute('aria-pressed') === 'false', 'region lock did not release');
    }
    stage = 'task-form';
    await page.getByRole('button', { name: '跟踪', exact: true }).click();
    const type = control('task-target-type');
    await type.waitFor();
    if (await type.evaluate(n => n.tagName === 'SELECT')) await type.selectOption('VEHICLE_DEMO');
    else {
      await type.click();
      await page.getByText(env.TY_BROWSER_VEHICLE_OPTION ?? '车辆演练', { exact: true }).last().click();
    }
    const target = control('task-target-id');
    if (await target.evaluate(n => n.tagName === 'SELECT')) await target.selectOption('V-01');
    else if (await target.evaluate(n => n.tagName === 'INPUT')) await target.fill('V-01');
    else {
      await target.click();
      await page.getByText('V-01', { exact: true }).last().click();
    }
    await control('task-create').click();
    inTask = true;
    stage = 'timeline-observation';
    const timeline = control('timeline');
    const first = timeline.locator('[data-testid^="tianyan-observation-"]').first();
    await first.waitFor({ state: 'visible' });
    await page.waitForFunction(() =>
      document.querySelectorAll('[data-testid^="tianyan-observation-"]').length >= 3);
    await first.click();
    stage = 'evidence-image';
    const screenshot = control('evidence-image');
    await screenshot.waitFor({ state: 'visible' });
    await screenshot.evaluate(async n => { await n.decode(); });
    const imageRgb = await screenshot.evaluate(img => {
      const c = document.createElement('canvas'); c.width = img.naturalWidth; c.height = img.naturalHeight;
      const ctx = c.getContext('2d'); ctx.drawImage(img, 0, 0);
      return [...ctx.getImageData(20, 20, 1, 1).data].slice(0, 3);
    });
    stage = 'evidence-video';
    await control('evidence-play').click();
    const media = control('evidence-media');
    await media.waitFor({ state: 'visible' });
    const videoRgb = await media.evaluate(async v => {
      v.muted = true;
      const rendered = new Promise(ok => {
        if (v.requestVideoFrameCallback) v.requestVideoFrameCallback(ok);
        else v.addEventListener('timeupdate', ok, { once: true });
      });
      // preload=metadata may never emit loadeddata until playback is requested.
      await Promise.race([Promise.all([v.play(), rendered]), new Promise((_, no) =>
        setTimeout(() => no(new Error('rendered frame timeout')), 12000))]);
      const c = document.createElement('canvas'); c.width = v.videoWidth; c.height = v.videoHeight;
      const ctx = c.getContext('2d'); ctx.drawImage(v, 0, 0); v.pause();
      return [...ctx.getImageData(20, 20, 1, 1).data].slice(0, 3);
    });
    for (const pixel of [imageRgb, videoRgb]) assert(Math.max(...pixel) - Math.min(...pixel) > 65, 'browser decoded blank/unexpected image');
    assert(imageRgb.every((channel, i) => Math.abs(channel - videoRgb[i]) < 35), 'browser recording and screenshot do not match selected synthetic footage');
    await page.screenshot({ path: resolve(art, 'selected-evidence-1440.png') });
    await page.setViewportSize({ width: 390, height: 844 });
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), '390 px desktop viewport overflows');
    await page.screenshot({ path: resolve(art, 'selected-evidence-390.png') });
    stage = 'stop';
    await control('return-to-latest').click();
    await control('task-stop').click();
    const stopConfirmation = env.TY_BROWSER_CONFIRM_STOP_SELECTOR;
    if (stopConfirmation) await page.locator(stopConfirmation).click();
    await control('task-stop').waitFor({ state: 'hidden' });
    inTask = false;
    if (env.TY_CHECK_MAP_FOCUS === '1') {
      stage = 'return-platform';
      await page.getByRole('button', { name: '返回平台', exact: true }).click();
      await page.waitForFunction(() => [...document.querySelectorAll('header')].some(e => e.getBoundingClientRect().height > 10));
    }
    return { chromium: browser.version(), imageRgb, videoRgb, viewportWidths: [1440, 390], recordingsDecodedInBrowser: 1,
      ...(env.TY_FULL_REGION_CATALOG === '1' ? { catalogueDistricts: ['110101','469001','659001','440106'] } : {}),
      ...(verifyControls ? { workbench: { keyboardSearch: true, dismissPopups: true, recentCards3to5: true,
        regionLockToggle: true, noWebGlFallback: true, actualAmapTiles: 'NOT_VERIFIED' } } : {}) };
  } catch (error) {
    console.error('Tianyan browser stage: ' + stage + ' (' + error.name + ')');
    if (stage === 'evidence-video') console.error('Tianyan media state: ' + JSON.stringify(
      await page.locator('video').first().evaluate(v => ({readyState:v.readyState, networkState:v.networkState,
        width:v.videoWidth, errorCode:v.error?.code ?? null, paused:v.paused})).catch(() => null)));
    throw new Error('Chromium ' + stage + ' failed (' + error.name + ')');
  } finally {
    if (inTask) {
      try {
        await control('task-stop').click({ timeout: 2000 });
        if (env.TY_BROWSER_CONFIRM_STOP_SELECTOR) await page.locator(env.TY_BROWSER_CONFIRM_STOP_SELECTOR).click({ timeout: 2000 });
        await control('task-stop').waitFor({ state: 'hidden', timeout: 3000 });
      } catch { /* operator must discard isolated lab DB after any failed browser exercise */ }
    }
    await context.close();
    await browser.close();
  }
}
