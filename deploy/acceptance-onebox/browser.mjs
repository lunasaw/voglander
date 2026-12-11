import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const [playwrightFile, chrome, ...origins] = process.argv.slice(2);
assert.equal(origins.length, 2);
assert.notEqual(origins[0], origins[1]);
origins.forEach((origin) => assert.match(origin, /^http:\/\/127\.0\.0\.1:[0-9]{4,5}$/));
const { chromium } = await import(pathToFileURL(playwrightFile));

async function check(origin) {
  const profile = await mkdtemp(join(tmpdir(), 'voglander-onebox-qa-'));
  let browser;
  try {
    browser = await chromium.launchPersistentContext(profile, {
      executablePath: chrome, headless: true, chromiumSandbox: true, serviceWorkers: 'block',
      args: ['--disable-background-networking', '--disable-sync', '--no-first-run',
        '--proxy-server=http://127.0.0.1:9', '--proxy-bypass-list=127.0.0.1'],
      timeout: 25000,
    });
    await browser.route('**/*', (route) =>
      new URL(route.request().url()).origin === origin ? route.continue() : route.abort()
    );
    // The chosen frontend's unauthenticated landing screen is intentional; no password is read.
    const page = browser.pages()[0] ?? await browser.newPage();
    await page.goto(origin + '/', { timeout: 30000, waitUntil: 'domcontentloaded' });
    await page.locator('input[type=password]').first().waitFor({ state: 'visible', timeout: 18000 });
    await page.getByRole('button', { name: /login|登录/i }).first().waitFor({ state: 'visible', timeout: 18000 });
    assert.equal(new URL(page.url()).origin, origin);
  } finally {
    try { await browser?.close(); } finally { await rm(profile, { recursive: true, force: true }); }
  }
}

const results = await Promise.allSettled(origins.map(check));
const fail = results.find((result) => result.status === 'rejected');
if (fail) throw fail.reason;
console.log('native_chromium_login_entry=2/2 distinct_profiles=2 sandbox=enabled');
