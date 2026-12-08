import assert from 'node:assert/strict';
import fs from 'node:fs';
import { randomBytes } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { setTimeout as sleep } from 'node:timers/promises';

const mode = process.argv[2] ?? 'first';
assert.ok(['first','restarted'].includes(mode));
const site = new URL(process.env.VOG_ACCEPTANCE_SITE ?? 'http://127.0.0.1:18080');
assert.equal(site.hostname, '127.0.0.1');
const prefix = site.origin + '/api';
const password = fs.readFileSync(process.env.VOG_ACCEPTANCE_PASSWORD_FILE, 'utf8').trim();
const project = process.env.VOG_ACCEPTANCE_PROJECT ?? 'voglander-acceptance';
assert.match(project, /^voglander-acceptance(?:-[a-z0-9-]+)?$/);
let bearer;
const request = async (method, path, body, authenticated = true) =>
  fetch(prefix + path, {
    method,
    headers: { 'content-type': 'application/json', ...(authenticated && bearer ? { Authorization: bearer } : {}) },
    body: body == null ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(8000),
  });
const success = async (method, path, body) => {
  const r = await request(method, path, body);
  assert.equal(r.status, 200, path);
  const result = await r.json();
  assert.equal(result.code, 0, path);
  return result.data;
};
const lab = '/business-settings/protocol-lab';
const proto = '/api/v1/lab/client/';
const samplesPath = '/business-settings/startup-samples';
const devicePage = '/api/v1/device/getPage?page=1&size=100';
assert.equal((await request('GET', lab, null, false)).status, 403);
const signed = await success('POST', '/auth/login', { username: 'admin', password });
bearer = 'Bearer ' + signed.accessToken;
const routeSettings = '/business-settings/amap/route';
assert.equal((await request('GET', routeSettings, undefined, false)).status, 403);
assert.deepEqual(await success('GET', routeSettings), { configured: mode === 'restarted' });
if (mode === 'first') {
  assert.equal((await request('PUT', routeSettings, { webServiceKey: 'incorrect-test-format' })).status, 400);
  const fixtureKey = randomBytes(16).toString('hex');
  assert.deepEqual(await success('PUT', routeSettings, { webServiceKey: fixtureKey }), { configured: true });
  assert.deepEqual(await success('GET', routeSettings), { configured: true });
  console.log('PASS route credential can be stored by an admin and never returned');
} else {
  assert.deepEqual(await success('DELETE', routeSettings), { configured: false });
  assert.deepEqual(await success('GET', routeSettings), { configured: false });
  console.log('PASS route credential persisted over restart and can be removed');
}
const samples = await success('GET', samplesPath);
assert.equal(samples.source, 'STARTUP_SAMPLE');
assert.equal(samples.items.length, 8);
assert.equal(new Set(samples.items.map(row => row.id)).size, 8);
console.log('PASS eight first-run samples are served without a seed step');
const state = await success('GET', lab);
assert.equal(state.available, true);
assert.equal(state.enabled, mode === 'first');
if (mode === 'first') {
  const params = await success('GET', proto + 'config');
  assert.equal(params.managedLocal, true);
  assert.equal(params.serverIp, '127.0.0.1');
  assert.equal((await request('POST', proto + 'register', { serverIp: '192.0.2.1' })).status, 400);
  const before = await success('POST', devicePage, {});
  assert.ok(!JSON.stringify(before).includes(params.clientId));
  await success('POST', proto + 'register', { expires: 1800 });
  let registered = false;
  for (let i = 0; i < 15; i++) {
    const result = spawnSync('docker', ['exec','-i', project + '-lab-backend-1','sh','-c',
      'read -r auth; curl -fsS --max-time 4 -H "Authorization: $auth" -H "Content-Type: application/json" -d "{}" "http://127.0.0.1:18181/api/v1/device/getPage?page=1&size=20"'],
      { input: bearer + '\n', encoding: 'utf8', timeout: 5000 });
    if (result.status === 0 && result.stdout.includes(params.clientId)) { registered = true; break; }
    await sleep(1000);
  }
  assert.ok(registered, 'SIP registration did not reach the isolated store');
  const after = await success('POST', devicePage, {});
  assert.ok(!JSON.stringify(after).includes(params.clientId), 'lab device leaked into production');
  assert.equal((await success('PUT', lab, { enabled: false })).enabled, false);
  assert.equal((await request('GET', proto + 'config')).status, 403);
  console.log('PASS lab default-on, real isolated SIP registration, and disable closes endpoint');
} else {
  assert.equal((await request('GET', proto + 'config')).status, 403);
  assert.equal((await success('PUT', lab, { enabled: true })).enabled, true);
  assert.equal((await success('GET', proto + 'config')).managedLocal, true);
  console.log('PASS lab remains off after same-volume restart and may be enabled again');
}
let time = 0;
let advances = 0;
for (let i = 0; i < 35 && advances < 2; ++i) {
  const n = await success('GET', '/api/v1/mediaNode/getByServerId/zlm-product');
  const next = typeof n.keepalive === 'number' ? n.keepalive : Date.parse(n.keepalive);
  if (next > time && Math.abs(Date.now() - next) < 65_000) {
    if (time > 0) advances++;
    time = next;
  }
  if (advances < 2) await sleep(2500);
}
assert.equal(advances, 2, 'ZLM must emit two heartbeats, not just a stale initial status');
assert.match(JSON.stringify(await success('GET', '/api/v1/mediaNode/listOnline')), /"zlm-product"/);
console.log('PASS two real ZLM heartbeats and online state');
