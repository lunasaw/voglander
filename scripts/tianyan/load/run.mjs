#!/usr/bin/env node
import assert from 'node:assert/strict';
import { Agent, request as netRequest } from 'node:http';
import { randomUUID } from 'node:crypto';
import { mkdir, readFile, readdir, readlink, rename, writeFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';

const E = process.env;
const argc = process.argv.slice(2);
const reportPath = resolve(E.TY_LOAD_REPORT ?? '/tmp/tianyan-load.json');
const sha = /^[a-f0-9]{40}$/i;
const scope = '440100';
const allowedCameras = new Set(['A', 'B', 'C', 'D']);
const perTaskObservers = Number(E.TY_LOAD_OBSERVERS_PER_TASK??5);
const fixtureKind='LOAD_FIXTURE';
const fixtureWidth=50;
const fixtureCameras=new Map([...allowedCameras,...Array.from({length:46},(_,i)=>
  'LOAD-'+String(i+5).padStart(3,'0'))].map((name,i)=>[name,i+1]));
const observers = perTaskObservers * 2;
const expectedStreams=argc.includes('--workspace')?2*observers:observers;
const streams={ready:0,peak:0,fullSince:null,fullMs:0};
const requestTimeout = 5000;
// Caller-owned transports: do not mistake the load generator's idle fetch sockets for server leakage.
const reads=new Agent({keepAlive:true,maxSockets:16,maxFreeSockets:12});
const subscriptions=new Agent({keepAlive:false,maxSockets:36});
const notes = [
  'Tracking is limited to A/B/C/D; optional 50-source events add no video inputs or inference workers.',
  'Observers are authenticated Node HTTP/SSE clients, not ten Chromium renderers.',
  'No actual AMap, external tenant, physical cameras, Redis failure injection, or production load.',
  'Process RSS/fd/thread readings are direct Linux process probes; task cleanup state and stable IDs are not media-server resource accounting.',
];
const limits = Object.freeze({ visibilityMs: 2000, geographyMs: 500 });
const metrics = [];
const tasks = [];
const errors = [];
const geo = new Histogram();
const live = new Histogram();
const workspaceLive = new Histogram();
const fixtureLive = new Histogram();
const regions = new Histogram();
const queriedEvents = new Histogram();
const resources = [];
let base, settings, start, end, sampleLoop, catalogCameras, cut, fail = false;
const report = { title: 'Tianyan V11 isolated synthetic API/SSE capacity', result: 'NOT_RUN', limitations: notes };
const urls = (path) => new URL('/api/tianyan/v1' + path, base);
const realLoopback = (u) => u.protocol === 'http:' && u.hostname === '127.0.0.1' && !u.username && !u.password && u.port && u.pathname === '/' && !u.search && !u.hash;
const finite = (value, lo, hi) => Number.isInteger(value) && value >= lo && value <= hi;
const safeSha = (val) => sha.test(val ?? '') ? val : null;
const auth = (token) => ({ Authorization: token.startsWith('Bearer ') ? token : 'Bearer ' + token });
const iso = (value) => typeof value === 'string' && value.endsWith('Z') ? Date.parse(value) : NaN;

function Histogram() {
  // Millisecond bins are fixed-size. A result is the exact bin upper edge, not interpolated.
  this.bins = new Uint32Array(30001);
  this.count = 0;
  this.max = 0;
  this.add = (ms) => {
    assert(Number.isFinite(ms) && ms >= 0, 'invalid latency waveform');
    const upper = Math.ceil(ms); this.count++;
    this.bins[Math.min(upper, 30000)]++;
    this.max = Math.max(this.max, upper);
  };
  this.quantile = (q) => {
    if (!this.count) return null;
    const n = Math.ceil(this.count * q);
    let cumulative = 0;
    for (let i = 0; i < this.bins.length; i++) {
      cumulative += this.bins[i];
      if (cumulative >= n) return i === 30000 ? this.max : i;
    }
    throw new Error('latency histogram counter overflow');
  };
  this.fields = () => ({ count: this.count, p50Ms: this.quantile(.50), p95Ms: this.quantile(.95), maxMs: this.count ? this.max : null });
}
function diagnostic(label) {
  errors.push(label);
  if (errors.length >= 12) throw new Error('error budget exhausted');
}
function expect(value, message) { if (!value) throw new Error(message); }
function parseFrame(raw) {
  let event = null, id = null; const data = [];
  for (const line of raw.split(/\r?\n/)) {
    if (line.startsWith('event:')) event = line.slice(6).trim();
    else if (line.startsWith('id:')) id = line.slice(3).trim();
    else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
  }
  if (!data.length) return null;
  const msg = JSON.parse(data.join('\n'));
  assert(msg && typeof msg === 'object', 'invalid SSE data');
  const type = event && event !== 'message' ? event : msg.type;
  return { type, cursor: msg.resumeCursor || id, msg };
}
function fixtureRow(row,fixture) {
  expect(fixture&&row?.kind===fixtureKind,'unexpected load-fixture event');
  const shape=/^压测合成上报 · (LOAD-[0-9]{3}) \/ ([1-9]\d{0,2}) \/ (A|B|C|D|LOAD-[0-9]{3})$/.exec(row.title??'');
  const camera=fixtureCameras.get(row.cameraId);
  expect(shape&&shape[1]===fixture.run&&shape[3]===row.cameraId&&camera,'unregistered fixture run or camera identity');
  const round=Number(shape[2]), received=iso(row.receivedAt);
  expect(round<=fixture.rounds&&/^[0-9a-f]{32}$/.test(row.eventId??''),'invalid fixture round/event identity');
  expect(row.evidenceId==null&&row.mediaUrl==null,'event-only fixture attached evidence or media');
  expect(Number.isFinite(received)&&Number.isFinite(iso(row.occurredAt)),'fixture event UTC missing');
  return {ordinal:(round-1)*fixtureWidth+camera,received};
}
function fixtureFrame(state,frame,now) {
  const row=frame.msg.payload;
  if(frame.type!=='event.upsert'||row?.kind!==fixtureKind)return;
  expect(settings?.fixture&&state.channel==='workspace'&&state.task.token===E.TY_LOAD_OWNER_TOKEN,
    'fixture event escaped the enrolled owner workspace');
  const next=fixtureRow(row,settings.fixture);
  expect(frame.msg.entityId===row.eventId&&frame.msg.revision===1,'fixture feed and persisted identity differ');
  expect(next.ordinal===state.fixtureOrdinal+1,'gapped, repeated or reordered fixture camera high-water');
  expect(!state.fixtureIds.has(row.eventId)&&next.received<=now+100,'duplicate fixture event or invalid receive time');
  state.fixtureOrdinal=next.ordinal;
  state.fixtureIds.add(row.eventId);
  state.fixtureCameras.add(row.cameraId);
  if(state.currentReady){state.fixtureLive++;fixtureLive.add(Math.max(0,now-next.received));}
  else state.fixtureReplay++;
}
function allowedEvent(row,token) {
  if(row.kind!==fixtureKind)return allowedCameras.has(row.cameraId);
  expect(settings?.fixture&&token===E.TY_LOAD_OWNER_TOKEN,'fixture event escaped enrolled owner API');
  fixtureRow(row,settings.fixture);
  return true;
}
function consume(state, frame, taskId, now) {
  if (!frame) return;
  const { type, cursor, msg } = frame;
  if (type === 'reset') { state.resets++; throw new Error('valid resume cursor unexpectedly requested reset'); }
  if (type === 'ready') {
    if (state.currentReady) throw new Error('duplicate ready in one stream');
    state.ready++; state.currentReady = true;
    if (cursor) state.cursor = cursor;
    return;
  }
  if (!['event.upsert','event.remove','observation.upsert','observation.remove','task.state','evidence.state'].includes(type)) return;
  if (!cursor) throw new Error('business frame has no resume cursor');
  if (state.cursorSeen.has(cursor)) { state.duplicates++; throw new Error('duplicate business cursor'); }
  state.cursorSeen.add(cursor); state.cursor = cursor;
  if (state.cursorSeen.size > (settings?.fixture?42000:20000)) throw new Error('safe cursor history bound reached');
  fixtureFrame(state,frame,now);
  if (type === 'observation.upsert') {
    if (msg.taskId !== taskId) {
      if (state.channel === 'workspace' && tasks.some(t=>t.id===msg.taskId && t.token===state.task.token)) return;
      throw new Error('another task observation seen outside its allowed feed');
    }
    if (!msg.entityId || !Number.isInteger(msg.revision)) throw new Error('observation frame incomplete');
    const row = msg.payload ?? msg;
    if (row.cameraId != null && !allowedCameras.has(row.cameraId)) throw new Error('nonfixture camera seen');
    const seen = state.observed.get(msg.entityId);
    if (seen != null && msg.revision <= seen) throw new Error('repeated or stale observation revision');
    state.observed.set(msg.entityId, msg.revision);
    if (state.observed.size > 10000) throw new Error('safe observation history bound reached');
    const received = iso(row.receivedAt);
    if (!Number.isFinite(received) || received > now + 100) throw new Error('invalid cursor observation receive UTC');
    state.cameras.add(row.cameraId);
    if (state.currentReady) { state.live++; (state.channel==='workspace'?workspaceLive:live).add(Math.max(0, now - received)); }
    else state.replay++;
    if (state.ready && state.connects > 1) state.postResumeFrames++;
  }
}
function connect(url, opts) {
  return new Promise((resolve,reject)=>{
    const request=netRequest(url,opts,resolve);
    request.once('error',reject);
    request.end(opts.body);
  });
}
async function req(path, token, { key, body, statuses = [200], signal, close = false } = {}) {
  const timeout = AbortSignal.timeout(requestTimeout);
  if (signal) signal = AbortSignal.any([signal, timeout]);
  const payload=body===undefined ? undefined : JSON.stringify(body);
  const r=await connect(urls(path),{agent:close?false:reads,signal:signal??timeout,method:payload===undefined?'GET':'POST',
    headers:{...auth(token),Accept:'application/json',...(payload===undefined?{}:{'Content-Type':'application/json','Content-Length':Buffer.byteLength(payload)}),
      ...(key?{'Idempotency-Key':key}:{})},body:payload});
  if(!statuses.includes(r.statusCode)){r.destroy();throw new Error('HTTP status outside expected bound: '+r.statusCode);}
  const chunks=[];let bytes=0;
  for await(const chunk of r){
    bytes+=chunk.length;
    if(bytes>8*1024*1024){r.destroy();throw new Error('API payload exceeds bound');}
    chunks.push(chunk);
  }
  const value=JSON.parse(Buffer.concat(chunks).toString());
  if(value.code!==0)throw new Error('unexpected API envelope');
  return value.data;
}
async function telemetry(pid, point) {
  if (!pid) return null;
  const raw = await readFile('/proc/' + pid + '/status', 'utf8');
  const rss = /^VmRSS:\s*(\d+) kB$/m.exec(raw);
  const threads = /^Threads:\s*(\d+)$/m.exec(raw);
  expect(rss && threads, 'unable to parse process telemetry');
  const fds = await readdir('/proc/' + pid + '/fd');
  const links=await Promise.all(fds.map(fd=>readlink('/proc/'+pid+'/fd/'+fd).catch(()=>'')));
  const row = { point, elapsedMs: start ? Date.now() - start : -1, rssKiB: Number(rss[1]), threads: Number(threads[1]),
    fds: fds.length, sockets:links.filter(v=>v.startsWith('socket:')).length, runnerRssKiB: Math.floor(process.memoryUsage().rss / 1024) };
  resources.push(row);
  return row;
}
async function poll(fn, waitMs, label) {
  const t = Date.now() + waitMs;
  do {
    const value = await fn();
    if (value) return value;
    await sleep(250);
  } while (Date.now() < t);
  throw new Error(label);
}
async function all(task,close=false) {
  let cursor; const rows = [];
  for (let page = 0; page < 110; page++) {
    const data = await req(`/tasks/${encodeURIComponent(task.id)}/observations?limit=100${cursor ? '&before=' + encodeURIComponent(cursor) : ''}`, task.token,{close});
    expect(Array.isArray(data.items), 'missing observation history page');
    rows.push(...data.items);
    if (!data.nextBefore) return rows;
    expect(data.nextBefore !== cursor, 'nonadvancing pagination cursor');
    cursor = data.nextBefore;
  }
  throw new Error('history exceeds safe pagination bound');
}
function newObserver(number, task, cursor, channel='task') {
  return { number, task, channel, consumer:randomUUID(), cursor, connects: 0, resumed: 0, forced: 0, remoteEnds: 0, overloadedReconnects: 0,
    readQueries: 0, ready: 0, currentReady: false, resets: 0, duplicates: 0, live: 0, replay: 0,
    postResumeFrames: 0, observed: new Map(), cursorSeen: new Set(), cameras: new Set(),
    fixtureOrdinal:0,fixtureIds:new Set(),fixtureCameras:new Set(),fixtureLive:0,fixtureReplay:0 };
}
async function stream(s, signal, getForceTime) {
  s.currentReady = false; s.connects++;
  let counted=false;
  if (s.cursor && s.connects > 1) s.resumed++;
  const url = urls('/feed');
  if(s.channel==='task')url.searchParams.set('taskId', s.task.id);
  if (s.cursor) url.searchParams.set('after', s.cursor);
  const epoch = new AbortController();
  let forced = false;
  const openingTimer=setTimeout(()=>epoch.abort(),8000);
  const timer = setInterval(() => {
    if (!signal.aborted && getForceTime() && s.currentReady && s.observed.size && Date.now() >= getForceTime()) {
      forced = true; epoch.abort();
    }
  }, 150);
  try {
    const r=await connect(url,{agent:subscriptions,signal:AbortSignal.any([signal,epoch.signal]),
      headers:{...auth(s.task.token),Accept:'text/event-stream','X-Tianyan-Consumer':s.consumer}});
    clearTimeout(openingTimer);
    if(r.statusCode===503){s.overloadedReconnects++;r.destroy();return;}
    if(r.statusCode!==200||!/text\/event-stream/i.test(r.headers['content-type']??'')){
      r.destroy();throw new Error('invalid HTTP/SSE connection '+r.statusCode);
    }
    const decode=new TextDecoder();let pending='';
    for await(const chunk of r){
      pending += decode.decode(chunk, {stream:true});
      if (pending.length > 1_000_000) throw new Error('SSE buffer exceeds bound');
      for (;;) {
        const match = /\r?\n\r?\n/.exec(pending);
        if (!match) break;
        consume(s, parseFrame(pending.slice(0, match.index)), s.task.id, Date.now());
        if(s.currentReady&&!counted){
          counted=true;streams.ready++;streams.peak=Math.max(streams.peak,streams.ready);
          if(streams.ready===expectedStreams)streams.fullSince=Date.now();
        }
        pending = pending.slice(match.index + match[0].length);
      }
    }
    if (!signal.aborted && !forced) s.remoteEnds++;
  } catch (error) {
    if (!(signal.aborted || forced)) {
      if (error.name === 'TypeError' || error.name === 'AbortError' || ['ECONNRESET','EPIPE','ECONNREFUSED'].includes(error.code)) s.remoteEnds++;
      else throw error;
    }
  } finally {
    clearInterval(timer); clearTimeout(openingTimer); epoch.abort();
    if(counted){
      if(streams.fullSince!=null){streams.fullMs+=Date.now()-streams.fullSince;streams.fullSince=null;}
      streams.ready--;
    }
  }
  if (forced) s.forced++;
}
async function observe(s, signal) {
  let forceAt = start + settings.reconnectMs + s.number * settings.staggerMs;
  while (!signal.aborted) {
    const [n, busy] = [s.forced, s.overloadedReconnects];
    await stream(s, signal, () => settings.mode==='smoke' && s.forced>0 ? null : forceAt);
    if (s.forced > n) forceAt = Date.now() + settings.reconnectMs;
    if (!signal.aborted) await sleep(s.overloadedReconnects>busy ? 1000 + s.number * 20 : 350, undefined, { signal }).catch(() => {});
  }
}
async function browse(s, version, signal) {
  await sleep(s.number * Math.floor(Math.min(settings.queryMs,1000) / observers), undefined, { signal }).catch(() => {});
  while (!signal.aborted) {
    try {
      const qs = new URLSearchParams({regionCode:scope,regionVersion:version,limit:'30'});
      let timer = performance.now();
      const r = await req('/regions?parentCode=440000&version=' + encodeURIComponent(version) + '&limit=30', s.task.token, { signal });
      const regionMs=performance.now()-timer; geo.add(regionMs); regions.add(regionMs);
      expect(Array.isArray(r.items), 'invalid geographic region page');
      timer = performance.now();
      const events = await req('/events?' + qs, s.task.token, { signal });
      const eventMs=performance.now()-timer; geo.add(eventMs); queriedEvents.add(eventMs);
      expect(Array.isArray(events.items) && events.items.every(row=>allowedEvent(row,s.task.token)), 'catalog scope leak or malformed read');
      s.readQueries += 2;
    } catch (e) {
      if(!signal.aborted){
        if(/^(fixture event escaped|unregistered fixture|event-only fixture)/.test(e.message))throw e;
        diagnostic(e instanceof Error&&e.message.startsWith('HTTP status')?e.message:'query observer read failed');
      }
    }
    await sleep(settings.queryMs, undefined, { signal }).catch(() => {});
  }
}
async function stop(task) {
  await req('/tasks/' + encodeURIComponent(task.id) + ':stop', task.token, {body:{},key:randomUUID(),statuses:[200,202]});
  const summary = await poll(async () => {
    const t = await req('/tasks/' + encodeURIComponent(task.id), task.token);
    return t.state==='STOPPED' && t.cleanupState==='DONE' && t;
  }, 20000, 'task did not reach STOPPED/DONE');
  task.closed=true;
  return summary;
}
function config() {
  base = new URL(E.TY_LOAD_BASE ?? 'http://127.0.0.1:24287');
  expect(realLoopback(base), 'use explicit loopback HTTP origin only');
  expect(E.TY_LOAD_OWNER_TOKEN && safeSha(E.TY_LOAD_BACKEND_SHA), 'synthetic owner token and exact backend SHA required');
  const mode = argc.includes('--smoke') ? 'smoke' : 'capacity';
  expect(finite(perTaskObservers,1,5)&&(mode==='smoke'||perTaskObservers===5),'five observers per task required outside smoke');
  const fixture=argc.includes('--event-fixture')?{run:E.TY_LOAD_FIXTURE_RUN??'LOAD-001',rounds:Number(E.TY_LOAD_FIXTURE_ROUNDS??0)}:null;
  if(fixture){
    expect(argc.includes('--workspace')&&E.TY_LOAD_SECOND_TOKEN&&E.TY_LOAD_SECOND_TOKEN!==E.TY_LOAD_OWNER_TOKEN,
      'fixture requires dual scopes and two distinct enrolled actors');
    expect(/^LOAD-[0-9]{3}$/.test(fixture.run)&&finite(fixture.rounds,1,360),'declare exact fixture run and bounded rounds');
  }
  const duration = Number(E.TY_LOAD_SECONDS ?? (mode === 'smoke' ? 40 : 1800));
  const reconnect = Number(E.TY_LOAD_RECONNECT_SECONDS ?? (mode === 'smoke' ? 8 : 120));
  const staggerMs = Number(E.TY_LOAD_STAGGER_MS ?? 2400);
  const queryMs = Number(E.TY_LOAD_QUERY_MS ?? 2000);
  const settleSeconds=Number(E.TY_LOAD_QUIESCE_SECONDS ?? 40);
  expect(finite(settleSeconds,20,90),'invalid finite resource quiescence bound');
  const pid = E.TY_LOAD_PID == null ? null : Number(E.TY_LOAD_PID);
  const maxRssMiB = E.TY_LOAD_MAX_RSS_MIB == null ? null : Number(E.TY_LOAD_MAX_RSS_MIB);
  expect(finite(duration, 22, 3600) && finite(reconnect, 4, duration-9) && finite(queryMs, 500, 30000) && finite(staggerMs,100,10000) && reconnect*1000 + (observers-1)*staggerMs < (duration-5)*1000, 'invalid load timing bounds');
  expect(pid == null || finite(pid, 2, 2**31-1), 'invalid Linux process ID');
  expect(maxRssMiB == null || (pid && finite(maxRssMiB, 64, 32768)), 'RSS bound requires process PID');
  return { mode, fixture, durationMs: duration*1000, reconnectMs: reconnect*1000, staggerMs, queryMs, pid, maxRssMiB,
    fdResidualLimit: 16, quiesceMs:settleSeconds*1000, sampleMs: mode==='smoke'?2500:10000, stopWaitMs:mode==='smoke'?3500:6000 };
}
async function auditFixture(workers,version){
  const fixture=settings.fixture, target=fixture.rounds*fixtureWidth, begun=performance.now();
  const owner=workers.filter(s=>s.channel==='workspace'&&s.task.token===E.TY_LOAD_OWNER_TOKEN);
  const peers=workers.filter(s=>s.channel==='workspace'&&s.task.token===E.TY_LOAD_SECOND_TOKEN);
  expect(owner.length===perTaskObservers&&peers.length===perTaskObservers,'missing isolation witnesses');
  const records=new Map();
  let pages=0, peerPages=0;
  // Inclusive SQL filter boundaries: use non-overlapping 60s chunks.
  for(let lower=start-120000;lower<=end;lower+=60000){
    const params=new URLSearchParams({kind:fixtureKind,q:fixture.run,regionVersion:version,limit:'100',
      from:new Date(lower).toISOString(),to:new Date(Math.min(end,lower+59999)).toISOString()});
    const peer=await req('/events?'+params,E.TY_LOAD_SECOND_TOKEN,{close:true});
    expect(Array.isArray(peer.items)&&!peer.items.length&&!peer.nextCursor,'fixture escaped into another actor snapshot');
    peerPages++;
    let cursor;
    for(let p=0;p<50;p++){
      const query=new URLSearchParams(params);if(cursor)query.set('cursor',cursor);
      const page=await req('/events?'+query,E.TY_LOAD_OWNER_TOKEN,{close:true});
      expect(Array.isArray(page.items),'fixture snapshot has no items');
      for(const row of page.items){
        const entry=fixtureRow(row,fixture);
        expect(!records.has(row.eventId),'duplicated fixture archive event identity');
        records.set(row.eventId,{ordinal:entry.ordinal,cameraId:row.cameraId});
        expect(records.size<=target,'excess fixture snapshot events');
      }
      pages++;
      if(!page.nextCursor)break;
      expect(page.nextCursor!==cursor&&p<49,'fixture archive cursor stalled or exceeded bound');
      cursor=page.nextCursor;
    }
  }
  const ordinals=new Set([...records.values()].map(r=>r.ordinal));
  const cameras=new Set([...records.values()].map(r=>r.cameraId));
  if(records.size!==target||ordinals.size!==target||cameras.size!==fixtureWidth)errors.push('fixture snapshot incomplete for declared rounds');
  for(const s of owner)if(s.fixtureOrdinal!==target||s.fixtureCameras.size!==fixtureWidth||s.fixtureIds.size!==records.size||
    [...s.fixtureIds].some(id=>!records.has(id)))errors.push('workspace observer '+s.number+' high-water or persisted fixture event mismatch');
  for(const s of peers)if(s.fixtureOrdinal)errors.push('fixture replay visible to second actor');
  return {required:target,snapshotEvents:records.size,snapshotOrdinals:ordinals.size,cameras:cameras.size,
    ownerWorkspaceStreams:owner.length,crossActorWorkspaceStreams:peers.length,
    contiguousHighWaters:owner.map(s=>s.fixtureOrdinal),
    secondaryIsolatedWorkspaceStreams:peers.filter(s=>!s.fixtureOrdinal).length,
    secondarySnapshotChecks:peerPages,ownerPages:pages,elapsedMs:Math.ceil(performance.now()-begun)};
}
async function run() {
  settings=config();
  Object.assign(report, { mode:settings.mode, backendSha:safeSha(E.TY_LOAD_BACKEND_SHA), frontendSha:safeSha(E.TY_LOAD_FRONTEND_SHA),
    scope: 'synthetic Guangzhou drills', workspacePlusTask:argc.includes('--workspace'),
    expectedSseConnections:expectedStreams, eventFixture:settings.fixture?{...settings.fixture,camerasPerRound:fixtureWidth,activeObservationScopeUnchanged:true}:null, reconnectStaggerMs:settings.staggerMs, forcedReconnectPeriodSeconds:settings.reconnectMs/1000,
    database: ['SQLite','MySQL','PostgreSQL'].includes(E.TY_LOAD_DB)?E.TY_LOAD_DB:null,
    jarSha256:/^[a-f0-9]{64}$/i.test(E.TY_LOAD_JAR_SHA256 ?? '')?E.TY_LOAD_JAR_SHA256:null, requestedSeconds:settings.durationMs/1000, expectedObservers:observers,
    admittedCameraLimit:allowedCameras.size, limits, actorCount:E.TY_LOAD_SECOND_TOKEN && E.TY_LOAD_SECOND_TOKEN !== E.TY_LOAD_OWNER_TOKEN ? 2 : 1 });
  const cap=await req('/capabilities',E.TY_LOAD_OWNER_TOKEN);
  expect(cap.enabled && typeof cap.regionVersion === 'string','Tianyan fixture is not enabled');
  const seeded=await req('/events?regionVersion='+encodeURIComponent(cap.regionVersion)+'&limit=100',E.TY_LOAD_OWNER_TOKEN);
  expect(Array.isArray(seeded.items) && seeded.items.length && seeded.items.every(e=>allowedEvent(e,E.TY_LOAD_OWNER_TOKEN)),
    'environment does not contain only the permitted fixture catalog');
  const knownNeighbor=await req('/events?regionCode=440600&regionVersion='+encodeURIComponent(cap.regionVersion)+'&limit=100',E.TY_LOAD_OWNER_TOKEN);
  expect(Array.isArray(knownNeighbor.items) && knownNeighbor.items.every(e=>allowedEvent(e,E.TY_LOAD_OWNER_TOKEN)), 'unexpected regional camera');
  catalogCameras=[...new Set([...seeded.items,...knownNeighbor.items].filter(e=>e.kind!==fixtureKind).map(e=>e.cameraId))].sort();
  const baseline=await telemetry(settings.pid,'idle-before-create');
  const targets=[['VEHICLE_DEMO','V-01',E.TY_LOAD_OWNER_TOKEN],['PERSON_DEMO','P-01',E.TY_LOAD_SECOND_TOKEN || E.TY_LOAD_OWNER_TOKEN]];
  for (const [targetType,targetRef,token] of targets) {
    const created=await req('/tasks',token,{body:{targetType,targetRef,regionCode:scope,regionVersion:cap.regionVersion},key:randomUUID(),statuses:[200,201]});
    expect(typeof created.taskId==='string' && !tasks.some(t=>t.id===created.taskId),'task was not created distinctly');
    tasks.push({ id:created.taskId, token, type:targetType, closed:false, cursor:created.snapshotCursor });
  }
  for (const task of tasks) {
    if (!task.cursor) task.cursor=(await req('/tasks/'+encodeURIComponent(task.id),task.token)).snapshotCursor;
    expect(typeof task.cursor==='string' && task.cursor.length>0,'snapshot cursor missing');
  }
  const clock = new AbortController();
  await mkdir(dirname(reportPath),{recursive:true});
  start=Date.now();
  const workers = tasks.flatMap((task,i)=>Array.from({length:perTaskObservers},(_,n)=>{
    const number=i*perTaskObservers+n;
    const active=newObserver(number,task,task.cursor);
    return argc.includes('--workspace')?[active,newObserver(number,task,undefined,'workspace')]:[active];
  })).flat();
  async function guard(name, fn) {
    try { await fn(); }
    catch (e) { errors.push(name+': '+(e instanceof Error && e.message.length<160 ? e.message : 'worker failed')); clock.abort(); }
  }
  sampleLoop=setInterval(()=>{ void guard('telemetry',async()=>{
    const proc=await telemetry(settings.pid,'steady');
    const progress={result:'RUNNING',elapsedSeconds:Math.round((Date.now()-start)/1000),
      readyStreams:streams.ready,peakReadyStreams:streams.peak,expectedStreams,
      scheduledReconnects:workers.reduce((a,w)=>a+w.forced,0),overloadedConnections:workers.reduce((a,w)=>a+w.overloadedReconnects,0),
      readQueries:geo.count,taskLiveRows:live.count,workspaceLiveRows:workspaceLive.count,fixtureLiveRows:fixtureLive.count,
      fixtureObservedHighWaters:settings.fixture?workers.filter(w=>w.channel==='workspace'&&w.task.token===E.TY_LOAD_OWNER_TOKEN).map(w=>w.fixtureOrdinal):undefined,rssKiB:proc?.rssKiB??null};
    const out=reportPath+'.progress';await writeFile(out+'.new',JSON.stringify(progress)+'\n');await rename(out+'.new',out);
  }); },settings.sampleMs);
  sampleLoop.unref();
  const workload = workers.flatMap(s=>[
    guard('SSE '+s.channel+' observer '+s.number,()=>observe(s,clock.signal)),
    ...(s.channel==='task'?[guard('browse observer '+s.number,()=>browse(s,cap.regionVersion,clock.signal))]:[]),
  ]);
  const cutoff=performance.now()+settings.durationMs;
  await sleep(Math.max(0,cutoff-performance.now()),undefined,{signal:clock.signal}).catch(()=>{});
  end=Date.now(); clock.abort(); clearInterval(sampleLoop);
  await Promise.all(workload);
  cut={ observedFrom:start+4000, observedBefore:end-4000 };
  for (const task of tasks) {
    const rows=await all(task);
    const eligible=rows.filter(r=>iso(r.receivedAt)>=cut.observedFrom && iso(r.receivedAt)<cut.observedBefore);
    const expected=new Set(eligible.map(r=>r.observationId));
    expect(expected.size===eligible.length, 'repeated observation in persisted keyset history');
    if(expected.size<3)errors.push(task.type+' emitted too few audit-window observations');
    for (const s of workers.filter(w=>w.task===task)) {
      const missing=[...expected].filter(id=>!s.observed.has(id)).length;
      metrics.push({ observer:s.number, scope:s.channel, taskType:task.type, connections:s.connects,resumedConnections:s.resumed,forcedReconnects:s.forced,
        remoteEnds:s.remoteEnds,overloadedReconnects:s.overloadedReconnects,readQueries:s.readQueries,ready:s.ready,resets:s.resets,duplicateCursors:s.duplicates,
        liveObservations:s.live,replayedObservations:s.replay,postResumeObservations:s.postResumeFrames,coverableObservations:expected.size,
        missedPersistedObservations:missing,cameras:[...s.cameras].filter(Boolean).sort(),
        fixtureHighWater:settings.fixture?s.fixtureOrdinal:undefined,fixtureCameras:settings.fixture?s.fixtureCameras.size:undefined,
        fixtureLive:settings.fixture?s.fixtureLive:undefined,fixtureReplay:settings.fixture?s.fixtureReplay:undefined });
      if(s.overloadedReconnects)errors.push(s.channel+' observer '+s.number+' received '+s.overloadedReconnects+' HTTP 503 during connection');
      if (!(s.forced>=1 && s.resumed>=1 && s.postResumeFrames>=1 && s.live>=1 && s.ready>=2 && (s.channel==='workspace' || s.readQueries>=2) && !s.resets && !s.duplicates && !missing))
        errors.push(s.channel+' observer '+s.number+' did not satisfy complete resumed delivery or query checks');
    }
  }
  if(streams.peak!==expectedStreams || streams.fullMs<1000)errors.push('the requested simultaneous stream population was not held');
  const stoppedAt=Date.now();
  const stopped=await Promise.all(tasks.map(stop));
  const timeToBothStoppedMs=Date.now()-stoppedAt;
  const stoppedRows = await Promise.all(tasks.map(all));
  await sleep(settings.stopWaitMs);
  const later = await Promise.all(tasks.map(all));
  for(let i=0;i<tasks.length;i++) {
    const ids = new Set(stoppedRows[i].map(r=>r.observationId));
    expect(later[i].every(r=>ids.has(r.observationId)),'new observation committed after task STOPPED/DONE');
  }
  const early=await telemetry(settings.pid,'after-stop-early');
  reads.destroy();subscriptions.destroy();
  if(baseline)await sleep(settings.quiesceMs-settings.stopWaitMs);
  const after=await telemetry(settings.pid,'after-close-client-pools-quiescence');
  const finalRows=await Promise.all(tasks.map(t=>all(t,true)));
  for(let i=0;i<tasks.length;i++){
    const ids=new Set(stoppedRows[i].map(r=>r.observationId));
    expect(finalRows[i].every(r=>ids.has(r.observationId)),'new observation committed after full cleanup quiescence');
  }
  report.cleanup={timeToBothStoppedMs,engineBothStopped:stopped.every(t=>t.state==='STOPPED'&&t.cleanupState==='DONE'),
    postStopSeconds:settings.stopWaitMs/1000,quiescenceSeconds:baseline?settings.quiesceMs/1000:null,newPostStopObservations:0,
    earlyFdDelta:baseline&&early?early.fds-baseline.fds:null,processDeltas:baseline&&after?{
      fd:after.fds-baseline.fds, sockets:after.sockets-baseline.sockets, threads:after.threads-baseline.threads, rssKiB:after.rssKiB-baseline.rssKiB}:null};
  if (baseline && after && after.fds-baseline.fds > settings.fdResidualLimit) errors.push('residual FD count exceeded bounded allowance');
  if ([regions,queriedEvents].some(h=>h.quantile(.95)==null || h.quantile(.95)>limits.geographyMs)) errors.push('geographic API p95 empty or above proposed gate');
  if ([live,...(argc.includes('--workspace')?[workspaceLive]:[])].some(h=>h.quantile(.95)==null||h.quantile(.95)>limits.visibilityMs)) errors.push('live observed received-to-delivery p95 empty or above proposed gate');
  if(settings.fixture){
    report.eventFixture.audit=await auditFixture(workers,cap.regionVersion);
    if(fixtureLive.quantile(.95)==null||fixtureLive.quantile(.95)>limits.visibilityMs)
      errors.push('fixture event receive-to-live workspace p95 empty or above proposed gate');
  }
  if (settings.maxRssMiB != null && Math.max(...resources.map(r=>r.rssKiB)) > settings.maxRssMiB*1024)
    errors.push('observed process RSS exceeded configured maximum');
  if (end-start < settings.durationMs-200) errors.push('workload ended before requested duration');
}
if (argc.includes('--self-test')) {
  const hist = new Histogram(); for(const sample of [2,5,30,39,40]) hist.add(sample);
  assert.deepEqual(hist.fields(),{count:5,p50Ms:30,p95Ms:40,maxMs:40});
  assert(!realLoopback(new URL('http://localhost:24287')));
  assert(!realLoopback(new URL('http://127.0.0.1:24287/more')));
  assert(realLoopback(new URL('http://127.0.0.1:24287')));
  assert.equal(parseFrame(': keepalive'),null);
  const state=newObserver(0,{id:'a'},'s0');
  consume(state,parseFrame('event: ready\r\nid: s1\r\ndata: {"type":"ready","resumeCursor":"s1"}'),'a',Date.now());
  const good={type:'observation.upsert',cursor:'s2',msg:{taskId:'a',entityId:'o1',revision:1,payload:{cameraId:'A',receivedAt:new Date().toISOString()}}};
  consume(state,good,'a',Date.now());
  assert.equal(state.live,1);
  assert.throws(()=>consume(state,good,'a',Date.now()),/duplicate/);
  assert.throws(()=>consume(state,{...good,cursor:'s3',msg:{...good.msg,taskId:'b'}},'a',Date.now()),/another task/);
  assert.throws(()=>consume(state,{type:'reset',cursor:'s4',msg:{}},'a',Date.now()),/reset/);
  settings={fixture:{run:'LOAD-001',rounds:360}};
  const at='2026-12-06T12:01:00.000Z';
  const last={eventId:'a'.repeat(32),kind:fixtureKind,cameraId:'LOAD-050',title:'压测合成上报 · LOAD-001 / 360 / LOAD-050',occurredAt:at,receivedAt:at};
  const first={...last,eventId:'b'.repeat(32),cameraId:'A',title:'压测合成上报 · LOAD-001 / 1 / A'};
  const frame=payload=>({type:'event.upsert',msg:{entityId:payload.eventId,revision:1,payload}});
  const ws=newObserver(1,{token:E.TY_LOAD_OWNER_TOKEN},undefined,'workspace');
  fixtureFrame(ws,frame(first),Date.parse(at));
  assert.equal(ws.fixtureOrdinal,1);
  assert.equal(fixtureRow(last,settings.fixture).ordinal,18000);
  assert.throws(()=>fixtureFrame(ws,frame(first),Date.parse(at)),/repeated/);
  assert.throws(()=>fixtureFrame(ws,frame(last),Date.parse(at)),/reordered/);
  assert.throws(()=>fixtureRow({...last,evidenceId:'fake'},settings.fixture),/attached evidence/);
  assert.throws(()=>fixtureFrame(newObserver(1,{token:E.TY_LOAD_OWNER_TOKEN}),frame(first),Date.parse(at)),/escaped/);
  console.log('load harness self-test PASS; no app exercised');
} else {
  try { await run(); }
  catch(e) { fail=true; errors.push(e instanceof Error && e.message.length<160 ? e.message : 'run failed'); }
  finally {
    if(sampleLoop) clearInterval(sampleLoop);
    for(const t of tasks.filter(t=>!t.closed)) {
      try { await stop(t); }
      catch { errors.push('failure-path task stop not independently verified'); }
    }
    reads.destroy();subscriptions.destroy();
  }
  Object.assign(report,{result:fail||errors.length?'FAIL':settings.pid&&settings.maxRssMiB!=null?'PASS_FOR_DECLARED_SYNTHETIC_SCOPE':'PARTIAL_NO_PROCESS_BOUND',
    elapsedSeconds:start&&end?(end-start)/1000:null,streamConcurrency:{peak:streams.peak,fullSteadyMs:streams.fullMs},catalogCameras,checkWindow:cut,geoMs:geo.fields(),geographicByEndpoint:{regionsMs:regions.fields(),eventsMs:queriedEvents.fields()},receiveToLiveSseMs:live.fields(),workspaceReceiveToLiveSseMs:workspaceLive.fields(),fixtureReceiveToLiveSseMs:fixtureLive.fields(),
    configuredMaxRssMiB:settings?.maxRssMiB??null,resources,observers:metrics,errors});
  await mkdir(dirname(reportPath),{recursive:true});
  await writeFile(reportPath,JSON.stringify(report,null,2)+'\n');
  await writeFile(reportPath+'.progress',JSON.stringify({result:report.result,elapsedSeconds:report.elapsedSeconds})+'\n');
  console.log(JSON.stringify({result:report.result,elapsedSeconds:report.elapsedSeconds,geoMs:report.geoMs,receiveToLiveSseMs:report.receiveToLiveSseMs,observerStreams:metrics.length,errors},null,2));
  if(fail||errors.length) process.exitCode=1;
}
