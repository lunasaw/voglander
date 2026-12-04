// Node 22+; Chromium with H.264 decode support (Chrome for Testing works).
import {spawn} from 'node:child_process';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';

const expected = process.argv[2] || 'FIRST_FRAME';
assert.ok(['FIRST_FRAME','NO_RTP'].includes(expected));
assert.ok(process.env.LAB_PASSWORD, 'Set LAB_PASSWORD before running');
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const dir = await mkdtemp(join(tmpdir(),'voglander-chrome-'));
const chrome = spawn(process.env.CHROME || 'chromium', ['--headless','--no-first-run','--no-proxy-server',
  '--allow-loopback-in-peer-connection','--autoplay-policy=no-user-gesture-required','--remote-debugging-port=0','--remote-debugging-address=127.0.0.1',
  '--disable-dev-shm-usage','--disable-gpu','--user-data-dir='+dir,
  '--force-webrtc-ip-handling-policy=' + (process.env.CHROME_IP_POLICY || 'default_public_and_private_interfaces'),
  ...(process.env.CHROME_NO_SANDBOX === '1' ? ['--no-sandbox'] : []), 'about:blank'], {stdio:['ignore','ignore','pipe']});
let spawnError;
let chromeLog = '';
chrome.stderr.setEncoding('utf8').on('data', chunk => { chromeLog = (chromeLog + chunk).slice(-2000); });
chrome.on('error', e => { spawnError = e; });
let ws;
try {
  let port;
  for (let i=0;i<120 && !port;i++) {
    if (spawnError || chrome.exitCode !== null) throw spawnError || new Error('Chromium exited '+chrome.exitCode);
    try { port = Number((await readFile(join(dir,'DevToolsActivePort'),'utf8')).split('\n')[0]); } catch {}
    if (!port) port = Number(/DevTools listening on ws:\/\/127\.0\.0\.1:(\d+)\//.exec(chromeLog)?.[1]);
    if (!port) await sleep(250);
  }
  assert.ok(port, 'CDP port unavailable: ' + chromeLog);
  const targets = await (await fetch('http://127.0.0.1:'+port+'/json/list')).json();
  ws = new WebSocket(targets.find(t => t.type === 'page').webSocketDebuggerUrl);
  await new Promise((resolve,reject) => {
    ws.addEventListener('open',resolve,{once:true}); ws.addEventListener('error',reject,{once:true});
  });
  const pending = new Map();
  let sequence = 0;
  ws.addEventListener('message', ({data}) => {
    const r = JSON.parse(data);
    const callback = pending.get(r.id);
    if (callback) {pending.delete(r.id); callback(r);}
  });
  const cmd = (method,params={}) => new Promise((resolve,reject) => {
    const id = ++sequence;
    const timer = setTimeout(() => {pending.delete(id); reject(new Error(method+' timeout'));},6500);
    pending.set(id, r => {clearTimeout(timer); r.error ? reject(new Error(r.error.message)) : resolve(r.result);});
    ws.send(JSON.stringify({id,method,params}));
  });
  const evaluate = async expression => {
    const r = await cmd('Runtime.evaluate',{expression,returnByValue:true});
    if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || 'Browser script error');
    return r.result.value;
  };
  await cmd('Emulation.setDeviceMetricsOverride',{width:1100,height:880,deviceScaleFactor:1,mobile:false});
  await cmd('Page.navigate',{url:'http://127.0.0.1:18181/lab-e2e/index.html'});
  const ready = '!!document.querySelector("#run") && document.querySelector("#run").dataset.loaded==="true"';
  for (let i=0;i<80 && !(await evaluate(ready).catch(() => false));i++) await sleep(100);
  assert.ok(await evaluate(ready),'Lab UI loaded');
  await evaluate(`document.querySelector('#password').value=${JSON.stringify(process.env.LAB_PASSWORD)};
    document.querySelector('#start').click(); true`);
  let state;
  const end = Date.now()+65000;
  while (Date.now()<end) {
    state=await evaluate(`({result:document.querySelector('#result').dataset.result,
      trace:document.querySelector('#trace').textContent})`);
    if (state.result && state.result !== '运行中') break;
    await sleep(250);
  }
  console.log(state?.trace || '(no browser trace)');
  assert.equal(state?.result, expected);
  if (process.env.LAB_SCREENSHOT) {
    const screenshot = await cmd('Page.captureScreenshot',{format:'png',captureBeyondViewport:true});
    await writeFile(process.env.LAB_SCREENSHOT, Buffer.from(screenshot.data,'base64'));
  }
  assert.match(state.trace,/REGISTER 200 OK/);
  assert.match(state.trace,/平台确认 INVITE 200 OK/);
  if (expected==='FIRST_FRAME') {
    assert.match(state.trace,/ZLM 确认收到 RTP/);
    assert.match(state.trace,/ZLM Hook 确认目标流注册/);
    assert.match(state.trace,/"presentedFrames":[1-9]/);
    await evaluate('document.querySelector("#stop").click(); true');
    for (let i=0;i<60 && (await evaluate('document.querySelector("#result").dataset.result'))!=='已清理';i++) await sleep(100);
  } else {
    assert.doesNotMatch(state.trace,/ZLM Hook 确认目标流注册|实际呈现首帧/);
  }
  console.log('PASS '+expected);
} finally {
  ws?.close();
  chrome.kill();
  await sleep(400);
  await rm(dir,{recursive:true,force:true,maxRetries:3});
}
