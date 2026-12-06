import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

const e = process.env;
const root = 'http://127.0.0.1:18181/api/v1';
const endpoint = '/live/talk';
const deviceId = '34020000001320000091';
const channelId = '34020000001320000092';
const expected = { deviceId, channelId };
const checks = {};
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
let token, live;
async function request(path, method = 'GET', body, useAuth = true) {
  let headers = useAuth && token ? { Authorization: 'Bearer ' + token } : {};
  let payload;
  if (Buffer.isBuffer(body)) {
    headers['Content-Type'] = 'application/octet-stream';
    payload = body;
  } else if (body) {
    headers['Content-Type'] = 'application/json';
    payload = JSON.stringify(body);
  }
  const reply = await fetch(path.startsWith("/auth/") ? "http://127.0.0.1:18181" + path : root + path, { method, headers, body: payload, signal: AbortSignal.timeout(4000) });
  return { status: reply.status, detail: await reply.json().catch(() => null) };
}
async function expect(path, method, status, body, withAuth = true) {
  const reply = await request(path, method, body, withAuth);
  assert.equal(reply.status, status, JSON.stringify({ path, status: reply.status, msg: reply.detail?.msg }));
  if (status === 200) assert.equal(reply.detail?.code, 0, reply.detail?.msg);
  return reply.detail?.data;
}
async function events() {
  return (await readFile(e.GB_TALK_EVENTS, 'utf8')).trim().split('\n').filter(Boolean)
    .flatMap(line => { try { return [JSON.parse(line)]; } catch { return []; } });
}
async function until(check, label, ms = 10000) {
  for (const end = performance.now() + ms; performance.now() < end;) {
    const result = await check();
    if (result) return result;
    await pause(140);
  }
  throw new Error('Not observed: ' + label);
}

async function start() {
  let refreshes = 0;
  let nextRefresh = performance.now() + 1500;
  const session = await until(async () => {
    const reply = await request(endpoint, 'POST', expected);
    // A SIP 200 for REGISTER precedes the platform's device/Catalog persistence.
    // Only retry the exact pre-ready errors; unexpected responses still fail.
    if ((reply.status === 404 && reply.detail?.msg === '找不到国标设备') ||
        (reply.status === 409 && reply.detail?.msg === '设备或通道离线')) {
      if (reply.status === 409 && refreshes < 2 && performance.now() >= nextRefresh) {
        // The first unsolicited catalog can arrive before the device record is committed.
        // Ask the product to query the real fixture again; do not inject a channel into the DB.
        const refreshed = await request('/device-cmd/query-catalog', 'POST', { deviceId });
        console.log('Talk fixture Catalog refresh:', refreshed.status,
          refreshed.detail?.code === 0 ? 'accepted' : 'not ready');
        refreshes += 1;
        nextRefresh = performance.now() + 2500;
      }
      return false;
    }
    assert.equal(reply.status, 200, JSON.stringify(reply));
    assert.equal(reply.detail?.code, 0);
    return reply.detail?.data;
  }, 'ready registered Catalog channel');
  assert.ok(session?.id);
  live = endpoint + '/' + session.id;
  await until(async () => (await expect(live, 'GET', 200))?.state === 'ready', 'real SIP answer');
  return live;
}
const tone = Buffer.alloc(1600);
for (let i = 0; i < tone.length / 2; i++) tone.writeInt16LE(Math.round(8000 * Math.sin(Math.PI * i / 4)), i * 2);

try {
  const auth = await expect('/auth/login', 'POST', 200, { username: 'admin', password: e.LAB_PASSWORD });
  token = auth?.accessToken;
  assert.ok(token);
  await until(async () => (await events()).some(x => x.event === 'registered'), 'registered simulator');
  await expect(endpoint, 'POST', 401, expected, false);
  await expect(endpoint, 'POST', 422, { deviceId, channelId: '34020000001320000999' });
  await start();
  assert.equal(await expect(endpoint + '/capability?' + new URLSearchParams(expected), 'GET', 200), true);
  await expect(endpoint, 'POST', 409, expected);
  await expect(live + '/audio', 'POST', 413, Buffer.alloc(1601));
  for (let i = 0; i < 5; i++) {
    await expect(live + '/audio', 'POST', 204, tone);
    await pause(120);
  }
  const trace = await events();
  assert.ok(trace.some(x => x.event === 'invite' && x.addressed_to_channel));
  assert.ok(trace.some(x => x.event === 'ack'));
  const decoded = await until(async () => (await events()).find(x => x.event === 'media' && x.rms > 500 && x.tone_hz === 1000), 'independent decoded tone');
  await expect(live, 'DELETE', 204);
  const bye = await until(async () => (await events()).find(x => x.event === 'bye'), 'BYE after stop');
  assert.ok(bye.packets >= decoded.packets && bye.millis_since_audio < 2000);
  await expect(live + '/audio', 'POST', 404, tone);
  checks.realSipToIndependentDecoder = { decoded, stoppedPackets: bye.packets, concurrentSpeakerRejected: true, anonymousRejected: true };
  live = undefined;

  const offset = (await events()).length;
  await start();
  for (let i = 0; i < 3; i++) {
    await expect(live + '/audio', 'POST', 204, tone);
    await pause(120);
  }
  const expired = await until(async () => (await events()).slice(offset).find(x => x.event === 'bye'), 'idle BYE');
  assert.ok(expired.millis_since_audio > 2400 && expired.millis_since_audio < 6500);
  await expect(live + '/audio', 'POST', 404, tone);
  checks.disconnectLeaseCloses = { elapsedAfterAudioMs: expired.millis_since_audio, packets: expired.packets };
  live = undefined;
  await writeFile(join(e.GB_TALK_EVIDENCE, 'api-result.json'), JSON.stringify(checks, null, 2));
  console.log(JSON.stringify(checks));
} finally {
  if (live) await request(live, 'DELETE').catch(() => {});
}
