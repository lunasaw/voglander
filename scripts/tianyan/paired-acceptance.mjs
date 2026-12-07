#!/usr/bin/env node
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { execFile } from 'node:child_process';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { resolve, dirname } from 'node:path';
import { promisify } from 'node:util';
import { setTimeout as sleep } from 'node:timers/promises';

const args = process.env;
const reportPath = resolve(args.TY_REPORT ?? '/tmp/tianyan-v11-acceptance.json');
const marks = [];
const taskIds = new Set();
const ff = promisify(execFile);
const mediaPixels = [];
const fixture = JSON.parse(await readFile(new URL('../../docs/contracts/tianyan/v1/fixtures/paired-lab-v1.json', import.meta.url)));
const user = args.TY_OWNER_TOKEN;
const other = args.TY_OTHER_TOKEN;
const ttl = Number(args.TY_TIMEOUT_MS ?? 50_000);
const endpoint = args.TY_BASE_URL ? new URL(args.TY_BASE_URL) : null;
const prefix = '/api/tianyan/v1';
const region = args.TY_REGION_CODE ?? '440100';
const seedPlan = args.TY_FULL_FIXTURE === '1';
const normalize = (str) => typeof str === 'string' ? str.toUpperCase().replaceAll('-', '_') : str;
const idOf = (row) => row?.observationId ?? row?.entityId ?? row?.id;
const tsOf = (row) => utc(row.observedAt);
const itemArray = (value) => Array.isArray(value) ? value : value?.items;
const assertRowList = (value) => {
  const rows = itemArray(value);
  assert(Array.isArray(rows), 'items list is missing');
  return rows;
};
const utc = (iso) => {
  assert(typeof iso === 'string' && /T\d\d:\d\d:\d\d(?:\.\d+)?Z$/.test(iso), 'expected UTC ISO-8601 ending Z');
  const ms = Date.parse(iso);
  assert(Number.isFinite(ms), 'invalid calendar time');
  return ms;
};

function loopback(url) {
  return ['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname) && ['http:', 'https:'].includes(url.protocol)
    && !url.username && !url.password;
}
function auth(token) { return token ? { Authorization: token.startsWith('Bearer ') ? token : 'Bearer ' + token } : {}; }
function dataUrl(path) { return new URL(prefix + path, endpoint); }
function unwrap(body) {
  if (body && Object.hasOwn(body, 'code')) {
    assert([0, 200, '0', '200', 'SUCCESS'].includes(body.code), 'non-success API envelope');
  }
  return body && Object.hasOwn(body, 'data') ? body.data : body;
}
async function request(path, { token = user, method = 'GET', body, key, statuses = [200], raw = false, accept = 'application/json' } = {}) {
  const res = await fetch(dataUrl(path), {
    method, redirect: 'error', signal: AbortSignal.timeout(8000),
    headers: { Accept: accept, ...auth(token), ...(body ? { 'Content-Type': 'application/json' } : {}),
      ...(key ? { 'Idempotency-Key': key } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  assert(statuses.includes(res.status), `unexpected HTTP ${res.status}; expected ${statuses.join('/')}; operation ${method} ${path.split('?')[0].replace(/\b[a-f0-9]{20,}\b/g, ':id')}`);
  if (raw) { await res.body?.cancel(); return res.status; }
  const value = await res.json();
  return unwrap(value);
}
async function poll(fn, note, wait = ttl) {
  const deadline = Date.now() + wait;
  do {
    const value = await fn();
    if (value) return value;
    await sleep(250);
  } while (Date.now() < deadline);
  throw new Error('deadline exceeded: ' + note);
}
async function check(name, fn) {
  const start = Date.now();
  try {
    const result = await fn();
    marks.push({ name, status: 'PASS', ms: Date.now() - start, ...(result ? { result } : {}) });
  } catch (e) {
    // No request paths, Authorization, response body, media URL or subprocess stderr are reported.
    marks.push({ name, status: 'FAIL', ms: Date.now() - start, error: e instanceof assert.AssertionError || e.message?.startsWith('deadline exceeded:') ? e.message : e.name });
    throw e;
  }
}
function note(name, why) { marks.push({ name, status: 'NOT_VERIFIED', reason: why }); }

async function readSse(after, task, predicate) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), ttl);
  const url = dataUrl('/feed');
  if (after != null) url.searchParams.set('after', after);
  if (task) url.searchParams.set('taskId', task);
  try {
    const res = await fetch(url, {
      headers: { Accept: 'text/event-stream', ...auth(user) }, signal: controller.signal, redirect: 'error',
    });
    assert.equal(res.status, 200, 'feed not connected');
    assert.match(res.headers.get('content-type') ?? '', /text\/event-stream/, 'not an SSE response');
    const decoder = new TextDecoder();
    let buf = '';
    for await (const chunk of res.body) {
      buf += decoder.decode(chunk, { stream: true });
      assert(buf.length < 262144, 'unsigned/broken SSE framing exceeded bound');
      for (;;) {
        const m = /\r?\n\r?\n/.exec(buf);
        if (!m) break;
        const frame = sseFrame(buf.slice(0, m.index));
        buf = buf.slice(m.index + m[0].length);
        if (frame && predicate(frame)) return frame;
      }
    }
    throw new Error('deadline exceeded: feed ended before required frame');
  } catch (e) {
    if (controller.signal.aborted) throw new Error('deadline exceeded: feed wait');
    throw e;
  } finally { clearTimeout(timer); controller.abort(); }
}
function sseFrame(block) {
  let type = 'message'; let id; const body = [];
  for (const line of block.split(/\r?\n/)) {
    if (line.startsWith('event:')) type = line.slice(6).trim();
    else if (line.startsWith('id:')) id = line.slice(3).trim();
    else if (line.startsWith('data:')) body.push(line.slice(5).replace(/^ /, ''));
  }
  if (!body.length) return null;
  const data = JSON.parse(body.join('\n'));
  return { type: type === 'message' ? data.type : type, id, data };
}

function lookupEvidence(row) {
  assert(row.evidenceId, 'confirmed hit has no evidence ID');
  return `/evidence/${encodeURIComponent(row.evidenceId)}:open`;
}
async function decode(url, kind) {
  const parsed = new URL(url, endpoint);
  assert(loopback(parsed), 'media redirected outside isolated fixture environment');
  const service = await fetch(parsed, {
    signal: AbortSignal.timeout(8000), redirect: 'error',
    headers: parsed.origin === endpoint.origin ? auth(user) : {},
  });
  assert(service.ok, 'fixture media fetch failed');
  assert.match(service.headers.get('content-type') ?? '', kind === 'IMAGE' ? /image\// : /video\/|application\/octet-stream/, 'wrong media content type');
  const reader = service.body.getReader();
  const chunks = []; let bytes = 0;
  try {
    for (;;) {
      const part = await reader.read();
      if (part.done) break;
      bytes += part.value.byteLength;
      assert(bytes <= 8 * 1024 * 1024, 'fixture media exceeds 8 MiB safety bound');
      chunks.push(Buffer.from(part.value));
    }
  } finally { await reader.cancel().catch(() => {}); }
  const tmp = (await import('node:os')).tmpdir();
  const { mkdtemp, rm } = await import('node:fs/promises');
  const dir = await mkdtemp(resolve(tmp, 'ty-decode-'));
  const path = resolve(dir, 'clip');
  try {
    await writeFile(path, Buffer.concat(chunks));
    const decoded = await ff(args.FFMPEG ?? 'ffmpeg', ['-nostdin', '-v', 'error', '-threads', '1', '-protocol_whitelist', 'file,pipe',
      '-i', path, '-vf', 'scale=1:1:flags=area', '-frames:v', '1', '-c:v', 'rawvideo', '-pix_fmt', 'rgb24', '-f', 'rawvideo', 'pipe:1'],
    { encoding: 'buffer', maxBuffer: 256 * 1024, timeout: 8000 });
    assert.equal(decoded.stdout.length, 3, 'decoder produced no complete RGB pixel');
    return [...decoded.stdout];
  } finally { await rm(dir, { recursive: true, force: true }); }
}
function hue([r, g, b]) {
  if (r > g + 55 && r > b + 55) return 'red';
  if (g > r + 55 && g > b + 55) return 'green';
  if (b > r + 55 && b > g + 55) return 'blue';
  if (r > 120 && g > 120 && b < Math.min(r, g) - 55) return 'yellow';
  return 'other';
}
function asEvidence(status, observation, kind) {
  assert.equal(normalize(status.openStatus), 'READY', 'evidence did not resolve READY');
  assert(typeof status.mediaUrl === 'string' && status.mediaUrl.length > 0, 'evidence media URL missing');
  if (status.cameraId != null) assert.equal(status.cameraId, observation.cameraId, 'played evidence camera mismatch');
  const capture = utc(status.captureAt);
  assert.equal(capture, tsOf(observation), 'evidence capture UTC not bound to observation');
  if (kind === 'RECORDING') {
    const from = utc(status.availableFrom), to = utc(status.availableTo);
    assert(from <= capture && capture < to, 'capture not inside UTC evidence window');
    assert(to - from <= 10000, 'not a bounded synthetic recording window');
  }
  if (status.expiresAt != null) assert(utc(status.expiresAt) > Date.now() - 5000, 'evidence expired at open');
  return status;
}
async function stopTask(task, key) {
  return request(`/tasks/${encodeURIComponent(task)}:stop`, { method: 'POST', key, statuses: [200, 202] });
}
function taskPath(task) { return '/tasks/' + encodeURIComponent(task); }
function createTask(type, target, version, key, token = user) {
  return request('/tasks', { token, method: 'POST', key, statuses: [200, 201],
    body: { targetType: type, targetRef: target, regionCode: region, regionVersion: version } });
}
function observations(task, suffix = '') {
  return request(taskPath(task) + '/observations' + suffix);
}
async function allObservations(task) {
  return assertRowList(await observations(task, '?limit=100'));
}
async function main() {
  assert(endpoint && loopback(endpoint) && endpoint.pathname === '/' && !endpoint.search && !endpoint.hash, 'TY_BASE_URL requires a loopback origin and no path');
  assert(user && other && user !== other, 'two distinct synthetic lab tokens required');
  assert(/^[a-f0-9]{40}$/.test(args.TY_BACKEND_SHA ?? ''), 'exact TY_BACKEND_SHA required');
  if (args.TY_BROWSER_MODULE) assert(/^[a-f0-9]{40}$/.test(args.TY_FRONTEND_SHA ?? ''), 'exact TY_FRONTEND_SHA required for paired browser');
  let version;
  await check('catalog.authorized-synthetic-cameras', async () => {
    const cap = await request('/capabilities');
    assert.equal(cap.enabled, true, 'Tianyan feature is disabled');
    assert(cap.regionVersion, 'missing regionVersion in capabilities');
    version = cap.regionVersion;
    utc(cap.serverTime);
    const rows = assertRowList(await request('/events?' + new URLSearchParams({ regionCode: region, regionVersion: version, limit: '100' })));
    assert(rows.length > 0 && rows.every(e => ['A', 'B', 'C'].includes(e.cameraId)), 'visible catalog leaked unapproved cameras or is empty');
    for (const e of rows) utc(e.occurredAt);
    return { rows: rows.length, allowedCameras: [...new Set(rows.map(e => e.cameraId))].sort() };
  });
  if (args.TY_FULL_REGION_CATALOG === '1') await check('catalog.full-snapshot-api', async () => {
    assert.equal(version, 'areacodes-2025-cc0');
    const regions = (query) => request('/regions?' + new URLSearchParams({version, ...query}));
    const provinces = assertRowList(await regions({limit:'50'}));
    assert.equal(provinces.length, 34);
    const samples = [
      ['110000','110101','东城区'], ['460000','469001','五指山市'],
      ['650000','659001','石河子市'], ['440100','440106','天河区'],
    ];
    for (const [parentCode, code, label] of samples) {
      const row = assertRowList(await regions({parentCode,q:label})).find(r=>r.code===code);
      assert.equal(row?.level,'DISTRICT'); assert.equal(row?.parentCode,parentCode);
    }
    const first=await regions({parentCode:'460000',limit:'1'});
    assert(first.nextCursor);
    const second=await regions({parentCode:'460000',limit:'1',cursor:first.nextCursor});
    assert.notEqual(first.items[0]?.code,second.items[0]?.code,'region cursor repeated first area');
    await request('/regions?version=fixture-v1',{statuses:[409],raw:true});
    await request('/tasks',{method:'POST',key:randomUUID(),statuses:[400],raw:true,
      body:{targetType:'VEHICLE_DEMO',targetRef:'V-01',regionCode:'469001',regionVersion:version}});
    const events=await request('/events?'+new URLSearchParams({regionCode:'469001',regionVersion:version}));
    assert.equal(assertRowList(events).length,0,'new area inherited simulated surveillance');
    return {provinces:provinces.length,checkedDistricts:samples.map(x=>x[1]),newDistrictGrantedTasks:false};
  });
  let task; const key = randomUUID();
  await check('task.create-idempotency', async () => {
    const [first, repeat] = await Promise.all([
      createTask('VEHICLE_DEMO', 'V-01', version, key), createTask('VEHICLE_DEMO', 'V-01', version, key),
    ]);
    task = first.taskId; if (task) taskIds.add(task); if (repeat.taskId) taskIds.add(repeat.taskId);
    assert(task && task === repeat.taskId, 'same key created different tasks');
    const conflict = await request('/tasks', { method: 'POST', key, statuses: [409], raw: true,
      body: { targetType: 'PERSON_DEMO', targetRef: 'P-01', regionCode: region, regionVersion: version } });
    assert.equal(conflict, 409, 'same key accepted changed body');
  });
  await check('auth.other-actor-and-anonymous', async () => {
    const privateTask = [403, 404];
    await request(taskPath(task), { token: other, statuses: privateTask, raw: true });
    await request(taskPath(task) + '/observations', { token: other, statuses: privateTask, raw: true });
    await request(taskPath(task) + ':stop', { token: other, method: 'POST', key: randomUUID(), statuses: privateTask, raw: true });
    await request('/feed?taskId=' + encodeURIComponent(task), { token: other, statuses: privateTask, raw: true, accept: 'text/event-stream' });
    await request(taskPath(task), { token: '', statuses: [401, 403], raw: true });
    const visible = assertRowList(await request('/tasks', { token: other }));
    assert(!visible.some(t => t.taskId === task), 'other actor task list discloses task');
  });
  await check('feed.disconnect-resume', async () => {
    const snapshot = await request(taskPath(task));
    assert(snapshot.snapshotCursor, 'task detail has no snapshot resume cursor');
    const match = (f) => f.type === 'observation.upsert' && f.data.taskId === task;
    const first = await readSse(snapshot.snapshotCursor, task, match);
    assert(first.id && first.data.revision >= 1, 'business frame lacks resume cursor or revision');
    const later = await readSse(first.id, task, match);
    assert.notEqual(later.id, first.id, 'resume replayed consumed feed row');
    assert.notEqual(later.data.entityId, first.data.entityId, 'resume did not advance to another observation');
    utc(later.data.payload?.observedAt ?? later.data.observedAt);
  });
  let footage;
  await check('timeline.abc-return-and-gap', async () => {
    footage = await poll(async () => {
      const rows = await allObservations(task);
      const hit = rows.filter(e => e.kind === 'HIT').sort((a, b) => tsOf(a) - tsOf(b) || (idOf(a) < idOf(b) ? -1 : 1));
      const firstA = hit.find(e => e.cameraId === 'A');
      const b = hit.find(e => e.cameraId === 'B' && firstA && tsOf(e) > tsOf(firstA) && (!seedPlan || tsOf(e) === utc(fixture.clock) + 20000));
      const c = hit.find(e => e.cameraId === 'C' && b && tsOf(e) > tsOf(b));
      const returnA = hit.find(e => e.cameraId === 'A' && c && tsOf(e) > tsOf(c));
      const gap = rows.find(e => e.kind !== 'HIT');
      return returnA && gap && { firstA, b, c, returnA, gap };
    }, 'waiting for synthetic A→B→C→A and a gap');
    const gap = footage.gap;
    assert(gap.position == null, 'gap has fabricated coordinates');
    assert(gap.evidenceId == null, 'gap claims playback evidence');
    const byCamera = (await request(taskPath(task))).lastEvidenceByCamera;
    const slots = Array.isArray(byCamera) ? byCamera.map(e => e.cameraId) : Object.keys(byCamera ?? {});
    for (const camera of ['A', 'B', 'C']) assert(slots.includes(camera), 'per-camera screenshot pointer missing');
  });
  await check('history.keyset-no-repeat', async () => {
    const page = await observations(task, '?limit=2');
    assert(page.nextBefore, 'history did not provide nextBefore');
    const a = assertRowList(page);
    const b = assertRowList(await observations(task, '?limit=2&before=' + encodeURIComponent(page.nextBefore)));
    assert(b.length && a.length === 2, 'malformed history page');
    assert(!b.some(e => a.some(x => idOf(x) === idOf(e))), 'keyset history returned already loaded observation');
    assert(tsOf(a.at(-1)) >= tsOf(b[0]), 'history order reversed across keyset boundary');
  });
  await check('evidence.decode-and-bind-utc', async () => {
    for (const [name, expected, expectedOffset] of seedPlan
      ? [['firstA','red',0],['b','blue',20],['c','green',40],['returnA','yellow',60]]
      : [['firstA','red'],['b','blue'],['c','green']]) {
      const obs = footage[name];
      if (expectedOffset != null) assert.equal(tsOf(obs), utc(fixture.clock) + expectedOffset * 1000, 'fixed clock fixture UTC mismatch');
      if (name === 'firstA') {
        await request(lookupEvidence(obs), { method: 'POST', body: { kind: 'IMAGE' }, token: other, statuses: [403, 404], raw: true });
      }
      for (const kind of ['IMAGE', 'RECORDING']) {
        const status = await poll(async () => {
          const val = await request(lookupEvidence(obs), { method: 'POST', body: { kind } });
          return val.openStatus === 'READY' && val;
        }, 'fixture evidence is not READY');
        asEvidence(status, obs, kind);
        const pixel = await decode(status.mediaUrl, kind);
        assert.equal(hue(pixel), expected, 'fixture audience received incorrect camera or UTC content');
        mediaPixels.push({ camera: obs.cameraId, kind, pixel, color: expected, captureAt: status.captureAt });
      }
    }
    return { frames: mediaPixels };
  });
  if (!seedPlan) note('evidence.fixed-clock-late-and-actual-empty-window', 'needs the replayable deterministic ingest fixture; backend auto-seeded smoke cannot establish those cases');
  if (seedPlan) {
    await check('timeline.late-hit-preserves-newer-camera', async () => {
      const row = await poll(async () => (await allObservations(task)).find(r => r.cameraId === 'B' && r.kind === 'HIT'
        && tsOf(r) === utc(fixture.clock) + 15000), 'late B arrival at observed +15sec');
      assert(utc(row.receivedAt) > utc(footage.returnA.receivedAt) && tsOf(row) < tsOf(footage.b),
        'late B must arrive after the return while retaining its older source clock');
      const map = (await request(taskPath(task))).lastEvidenceByCamera;
      const last = Array.isArray(map) ? map.find(r => r.cameraId === 'B') : map?.B;
      assert(last && last.evidenceId === footage.b.evidenceId, 'late B replaced latest-camera evidence');
    });
    await check('evidence.empty-window-no-live-fallback', async () => {
      const empty = await poll(async () => (await allObservations(task)).find(row =>
        row.cameraId === 'C' && row.kind === 'HIT' && tsOf(row) === utc(fixture.clock) + 50000),
      'fixed C +50s observation');
      const status = await request(lookupEvidence(empty), { method: 'POST', body: { kind: 'RECORDING' } });
      assert.equal(status.openStatus, 'NO_RECORDING', 'empty recording did not explicitly return NO_RECORDING');
      assert(!status.mediaUrl, 'empty recording fabricated playback URL');
      const still = await request(lookupEvidence(empty), { method: 'POST', body: { kind: 'IMAGE' } });
      asEvidence(still, empty, 'IMAGE');
      assert.equal(hue(await decode(still.mediaUrl, 'IMAGE')), 'green', 'empty recording lost its still evidence');
    });
  }
  const requireProvider = args.TY_REQUIRE_ACTUAL_AMAP_ROUTES === '1';
  if (args.TY_CHECK_ROUTE_MODES === '1' || requireProvider) {
    await check('route.driving-vs-walking-reference-only', async () => {
      const route = (id, from, to) => request(taskPath(id) + '/reference-routes:resolve', { method: 'POST',
        body: { fromObservationId: idOf(from), toObservationId: idOf(to) } });
      const forward = await route(task, footage.firstA, footage.c);
      const returning = await route(task, footage.c, footage.returnA);
      assert.notEqual(forward.routeKey, returning.routeKey, 'directed return reused forward route key');
      assert.equal(returning.mode, 'DRIVING', 'wrong mode for vehicle drill');
      for (const val of [forward, returning]) {
        assert.equal(val.referenceOnly, true, 'route mislabeled as actual movement');
        if (val.status !== 'READY') assert(!val.path?.length, 'unavailable route fabricated a line');
      }
      const personTask = (await createTask('PERSON_DEMO', 'P-01', version, randomUUID())).taskId;
      assert(personTask, 'person drill missing task ID'); taskIds.add(personTask);
      const [a, b] = await poll(async () => {
        const rows = await allObservations(personTask);
        const a = rows.find(r => r.cameraId === 'A' && r.kind === 'HIT');
        const b = rows.find(r => r.cameraId === 'B' && r.kind === 'HIT');
        return a && b && [a, b];
      }, 'waiting for person A/B observations');
      const walk = await route(personTask, a, b);
      assert.equal(walk.mode, 'WALKING', 'wrong mode for person drill');
      assert.equal(walk.referenceOnly, true, 'person route mislabeled as actual movement');
      if (walk.status !== 'READY') assert(!walk.path?.length, 'unavailable walking route fabricated a line');
      if (requireProvider) {
        for (const [label, value] of [['drive A-C',forward],['drive C-A',returning],['walk A-B',walk]]) {
          assert.equal(value.status, 'READY', label + ': live route not available');
          assert(value.path?.length > 2 && value.path.every(p =>
            Number.isFinite(p.longitude) && Number.isFinite(p.latitude) &&
            Math.abs(p.longitude) <= 180 && Math.abs(p.latitude) <= 90), label + ': provider geometry missing');
        }
      }
      await stopTask(personTask, randomUUID());
      await poll(async () => { const t = await request(taskPath(personTask)); return t.state === 'STOPPED' && t.cleanupState === 'DONE'; }, 'person task stop cleanup');
      taskIds.delete(personTask);
    });
  } else note('route.driving-vs-walking-reference-only', 'set TY_CHECK_ROUTE_MODES=1 after route resolver is available; no AMap network proof here');
  await check('task.stop-idempotent-cleanup', async () => {
    const stopKey = randomUUID();
    await stopTask(task, stopKey);
    await stopTask(task, stopKey);
    await poll(async () => {
      const state = await request(taskPath(task));
      return state.state === 'STOPPED' && state.cleanupState === 'DONE';
    }, 'STOPPED with cleanup DONE');
    taskIds.delete(task);
    const known = await allObservations(task);
    assert(known.some(r => idOf(r) === idOf(footage.returnA)), 'stopped task lost retained history');
    await sleep(Number(args.TY_POSTSTOP_MS ?? 3500));
    const later = await allObservations(task);
    const ids = new Set(known.map(idOf));
    assert(later.every(r => ids.has(idOf(r))), 'observations accepted after terminal stop');
  });
  if (args.TY_BROWSER_MODULE) {
    await check('browser.production-build-and-evidence', async () => {
      const { runBrowser } = await import('./paired-browser.mjs');
      return runBrowser({ fixture, playwrightModule: args.TY_BROWSER_MODULE, loopback, assert });
    });
  } else note('browser.production-build-and-evidence', 'real production browser not configured; API decode is not browser acceptance');
  note('three-database-migration-and-resource-audit', 'run each configured engine and collect implementation-side resource counters separately');
  if (!requireProvider) note('actual-amap-reference-route', 'real AMap smoke separate from deterministic/core QA');
}

if (process.argv.includes('--self-test')) {
  assert.equal(sseFrame(': ping'), null);
  assert.deepEqual(sseFrame('event: ready\r\nid: xyz\r\ndata: {"resumeCursor":"xyz"}'), { type: 'ready', id: 'xyz', data: { resumeCursor: 'xyz' } });
  assert.equal(sseFrame('data: {"type":"observation.upsert"}').type, 'observation.upsert');
  assert.deepEqual(unwrap({code:200,data:{taskId:'lab-only'}}), {taskId:'lab-only'});
  assert.throws(() => unwrap({code:403,data:{taskId:'bad'}}));
  assert.equal(hue([214,27,34]), 'red');
  assert.equal(hue([33,172,36]), 'green');
  assert.equal(hue([28,32,213]), 'blue');
  assert.equal(hue([205,192,28]), 'yellow');
  assert.throws(() => utc('2026-12-06T20:00:00+08:00'));
  assert(!loopback(new URL('https://example.com')));
  assert(loopback(new URL('http://127.0.0.1:8080')));
  console.log('harness parser/status/UTC/color/loopback self-test passed; no application tested');
} else {
  let failure = false;
  try { await main(); }
  catch (e) {
    failure = true;
    if (!marks.some(m => m.status === 'FAIL')) marks.push({ name: 'setup', status: 'FAIL', error: e instanceof assert.AssertionError ? e.message : e.name });
  } finally {
    for (const task of taskIds) {
      try { await stopTask(task, randomUUID()); }
      catch { marks.push({ name: 'cleanup.failure-path-stop', status: 'FAIL', error: 'lab task stop request failed' }); failure = true; }
    }
  }
  const evidence = {
    profile: seedPlan ? 'deterministic-fixture' : 'backend-autoseed-smoke',
    backendSha: args.TY_BACKEND_SHA ?? null, frontendSha: args.TY_FRONTEND_SHA ?? null,
    result: failure ? 'FAIL' : marks.some(m=>m.status==='NOT_VERIFIED') ? 'PARTIAL' : 'PASS',
    checks: marks,
  };
  await mkdir(dirname(reportPath), { recursive: true });
  await writeFile(reportPath, JSON.stringify(evidence, null, 2) + '\n');
  console.log(JSON.stringify(evidence, null, 2));
  if (failure) process.exitCode = 1;
}
