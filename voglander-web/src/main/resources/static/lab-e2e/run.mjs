import {diagnose} from './trace.mjs';

const el = id => document.getElementById(id);
const loopback = ['localhost', '127.0.0.1', '[::1]'].includes(location.hostname);
const zlm = new URL('http://127.0.0.1:18082');
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
let latest = null;
let running = false;
const video = el('video');
function log(label, data) {
  el('trace').textContent += new Date().toISOString().slice(11, 23)
    + '  ' + label + (data ? '  ' + JSON.stringify(data) : '') + '\n';
}
async function api(ctx, path, body) {
  const res = await fetch(path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: {
      ...(body === undefined ? {} : {'Content-Type': 'application/json'}),
      ...(ctx.token ? {Authorization: 'Bearer ' + ctx.token} : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(22000),
    cache: 'no-store',
  });
  const json = await res.json().catch(() => {throw new Error(path + ': HTTP ' + res.status + ' 返回了非 JSON 响应');});
  if (!res.ok || json.code !== 0) throw new Error(path + ': ' + (json.msg || res.status));
  return json.data;
}
async function waitFor(check, ms, message) {
  const end = performance.now() + ms;
  do {
    const match = await check();
    if (match) return match;
    await pause(120);
  } while (performance.now() < end);
  throw new Error(message);
}
async function subscribe(ctx) {
  // The existing local SSE endpoint requires its token query parameter. Never include it in the trace.
  const url = '/api/v1/stream/events?' + new URLSearchParams({topics:'device,clientcmd,session,live', token:ctx.token});
  const res = await fetch(url, {signal:ctx.sse.signal, cache:'no-store', referrerPolicy:'no-referrer'});
  if (!res.ok || !res.headers.get('content-type')?.includes('text/event-stream')) {
    throw new Error('SSE 订阅失败');
  }
  (async () => {
    const reader = res.body.pipeThrough(new TextDecoderStream()).getReader();
    let buffer = '';
    try {
      while (true) {
        const {done, value} = await reader.read();
        if (done) return;
        buffer += value;
        let boundary;
        while ((boundary = buffer.match(/\r?\n\r?\n/))) {
          const lines = buffer.slice(0, boundary.index).split(/\r?\n/);
          buffer = buffer.slice(boundary.index + boundary[0].length);
          const topic = lines.find(l => l.startsWith('event:'))?.slice(6).trim();
          const data = lines.filter(l => l.startsWith('data:')).map(l => l.slice(5).trimStart()).join('\n');
          if (topic && data) {
            try { ctx.events.push({topic, data: JSON.parse(data)}); } catch { /* heartbeat/non-JSON */ }
            if (ctx.events.length > 300) ctx.events.shift();
          }
        }
      }
    } catch (e) { if (!ctx.sse.signal.aborted) log('SSE 中断', e.message); }
    finally { reader.releaseLock(); }
  })();
}
const event = (ctx, topic, match) => ctx.events.find(e => e.topic === topic && match(e.data))?.data;
async function probeRtp(ctx) {
  const url = new URL('/index/api/getRtpInfo', zlm);
  url.search = new URLSearchParams({stream_id: ctx.stream, app: 'rtp', secret: 'voglander-local-lab'});
  const res = await fetch(url, {signal: AbortSignal.timeout(1600), cache: 'no-store'});
  const data = await res.json();
  if (!res.ok || data.code !== 0 || typeof data.exist !== 'boolean') throw new Error('getRtpInfo 响应异常');
  ctx.rtpProbe = true;
  if (ctx.sip) ctx.probedAfterSip = true;
  if (data.exist && Number(data.peer_port) > 0 && !ctx.rtp) {
    ctx.rtp = true;
    log('ZLM 确认收到 RTP', {localPort: data.local_port, peerPort: data.peer_port});
  }
}
async function playback(ctx) {
  const pc = ctx.pc = new RTCPeerConnection({iceServers: []});
  pc.addTransceiver('video', {direction: 'recvonly'});
  pc.ontrack = ({track}) => { video.srcObject = new MediaStream([track]); };
  await pc.setLocalDescription(await pc.createOffer());
  // ZLM advertises its ICE-lite host candidates in the answer. Do not wait indefinitely
  // for interface discovery in headless or restricted browsers.
  await waitFor(() => pc.iceGatheringState === 'complete', 1500, 'ICE pending').catch(() => {});
  const url = new URL('/index/api/whep', zlm);
  url.search = new URLSearchParams({app: 'rtp', stream: ctx.stream});
  const res = await fetch(url, {method:'POST', headers:{'Content-Type':'application/sdp'},
    body:pc.localDescription.sdp, signal:AbortSignal.timeout(6500)});
  if (res.status !== 201) throw new Error('WHEP HTTP ' + res.status);
  const resource = res.headers.get('Location');
  if (resource && new URL(resource, url).origin === zlm.origin) ctx.resource = new URL(resource, url);
  await pc.setRemoteDescription({type:'answer', sdp:await res.text()});
  return await new Promise((resolve, reject) => {
    const timer = setTimeout(() => {video.cancelVideoFrameCallback(frame); reject(new Error('等待解码渲染首帧超时，ICE=' + pc.iceConnectionState + '，DTLS=' + pc.connectionState));}, 9000);
    const frame = video.requestVideoFrameCallback((_, info) => {
      clearTimeout(timer);
      resolve({width:info.width, height:info.height, presentedFrames:info.presentedFrames});
    });
  });
}
async function clean(ctx) {
  if (!ctx) return;
  if (ctx.keepalive) clearInterval(ctx.keepalive);
  ctx.sse.abort();
  ctx.pc?.close();
  video.srcObject = null;
  if (ctx.resource) await fetch(ctx.resource, {method:'DELETE',signal:AbortSignal.timeout(2000)}).catch(() => {});
  if (ctx.liveStarted) await api(ctx, '/api/v1/live/stop', {streamId:ctx.stream}).catch(e => log('直播停止',e.message));
  if (ctx.registered) {
    await api(ctx, '/api/v1/lab/client/push/stop', {}).catch(e => log('源流停止',e.message));
    await api(ctx, '/api/v1/lab/client/unregister', {}).catch(e => log('设备注销',e.message));
  }
  if (latest === ctx) latest = null;
}
function result(value) {
  el('result').textContent = value;
  el('result').dataset.result = value;
}
el('stop').addEventListener('click', async () => {if (!running) { await clean(latest); result('已清理'); }});
el('run').addEventListener('submit', async ev => {
  ev.preventDefault();
  if (running || !loopback) return;
  running = true;
  el('start').disabled = el('stop').disabled = true;
  await clean(latest);
  const ctx = latest = {events: [], sse: new AbortController()};
  el('trace').textContent = '';
  result('运行中');
  let preflight = true;
  try {
    const auth = await api(ctx, '/auth/login', {username:el('username').value, password:el('password').value});
    ctx.token = auth.accessToken;
    const lab = await api(ctx, '/api/v1/lab/client/config');
    if (lab.targetCustomized || lab.serverIp !== '127.0.0.1') throw new Error('请使用独立的本机 SIP 自环 Lab');
    const deviceId = lab.clientId;
    if (!/^\d{20}$/.test(deviceId)) throw new Error('Lab 模拟设备编码无效');
    // This follows LabChannelHolder's documented fixture convention, not production GB28181 addressing.
    const channelId = deviceId.slice(0,18) + '01';
    ctx.stream = 'gb_live_' + deviceId + '_' + channelId;
    log('验证场景', lab.pushAuto ? '正常点播' : '仅 SIP 应答，不发媒体');
    await probeRtp(ctx);
    if (ctx.rtp) throw new Error('发现已有活跃验收流；请先停止旧会话');
    const nodes = await api(ctx, '/api/v1/mediaNode/listEnabled');
    if (!Array.isArray(nodes)) throw new Error('无法读取可用的流媒体节点');
    if (nodes.some(n => n.serverId !== 'zlm-lab' || n.host.replace(/\/$/,'') !== zlm.origin)) {
      throw new Error('发现非 Lab 媒体节点；拒绝运行，请使用隔离数据库');
    }
    if (!nodes.length) {
      await api(ctx, '/api/v1/mediaNode/insert', {serverId:'zlm-lab', name:'本机闭环验收',
        host:zlm.origin, secret:'voglander-local-lab', enabled:true, hookEnabled:true, weight:1});
    }
    log('已确认点播使用本机 ZLM 节点');
    const subscribeDeadline = setTimeout(() => ctx.sse.abort(), 18500);
    try { await subscribe(ctx); } finally { clearTimeout(subscribeDeadline); }
    await api(ctx, '/api/v1/lab/client/register', {});
    ctx.registered = true;
    await waitFor(() => event(ctx,'clientcmd.register.ok', d => d.clientId === lab.serverId), 5500, '未收到 REGISTER 200 OK');
    log('REGISTER 200 OK', {deviceId});
    await api(ctx, '/api/v1/lab/client/catalog/push', {channelCount:1});
    await waitFor(() => api(ctx,'/api/v1/deviceChannel/get',{deviceId,channelId}).catch(() => null),
      5500,'目录未落库');
    log('CATALOG 通道已可见', {channelId});
    preflight = false;
    const live = api(ctx, '/api/v1/live/start', {deviceId, channelId, protocol:'WEBRTC',streamMode:'UDP'})
      .then(data => {ctx.liveStarted = true; return {data};}, error => { ctx.liveError = error; return {error}; });
    const invite = await waitFor(() => {
      if (ctx.liveError) throw ctx.liveError;
      return event(ctx,'clientcmd.invite', d => d.clientId === channelId && d.callId);
    },
      7000,'设备未收到 INVITE');
    log('设备收到 INVITE', {callId:invite.callId, rtpPort:invite.mediaPort, ssrc:invite.ssrc});
    await waitFor(() => event(ctx,'session.invite_ok', d => d.callId === invite.callId), 5000,'未收到平台 INVITE 200 OK');
    ctx.sip = true;
    log('平台确认 INVITE 200 OK', {callId:invite.callId});
    const observe = async () => {
      for (let n=0; n<120 && !ctx.done && !ctx.rtp; n++) {
        await probeRtp(ctx).catch(() => {});
        await pause(120);
      }
    };
    const monitor = observe();
    let outcome;
    try { outcome = await live; } finally { ctx.done = true; await monitor; }
    if (outcome.error) {
      const failure = await waitFor(() => event(ctx,'live.failed', d => d.streamId === ctx.stream),
        1300,'未收到超时事件').catch(() => null);
      if (failure) log('Voglander 点播失败事件', {streamId:ctx.stream,reason:failure.reason});
      throw outcome.error;
    }
    if (outcome.data.streamId !== ctx.stream) throw new Error('返回的流标识与验收目标不符');
    await probeRtp(ctx);
    await waitFor(() => event(ctx,'live.ready', d => d.streamId === ctx.stream), 3000,'未收到对应的 ZLM 注册事件');
    ctx.ready = true;
    log('ZLM Hook 确认目标流注册', {streamId:ctx.stream});
    const frame = await playback(ctx);
    ctx.frame = frame.width > 0 && frame.height > 0 && frame.presentedFrames > 0;
    log('浏览器实际呈现首帧', frame);
    if (!ctx.frame || !ctx.rtp) throw new Error('缺少首帧或 RTP 证明');
    ctx.keepalive = setInterval(() => api(ctx,'/api/v1/live/keepalive',{streamId:ctx.stream}).catch(() => {}), 15000);
    result(diagnose(ctx));
  } catch (error) {
    const status = preflight ? 'PREFLIGHT_FAILED'
      : ctx.sip && !ctx.rtp && !ctx.probedAfterSip ? 'RTP_PROBE_UNAVAILABLE' : diagnose(ctx);
    log('诊断结果', {status, detail:error.message});
    result(status);
    await clean(ctx);
  } finally {
    running = false;
    el('start').disabled = el('stop').disabled = false;
  }
});
el('run').dataset.loaded = 'true';
