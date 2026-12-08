import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { chromium } from 'playwright';
const site = new URL(process.env.VOG_ACCEPTANCE_SITE);
assert.equal(site.origin, 'http://127.0.0.1:18080');
assert.equal(process.env.VOG_ACCEPTANCE_PROJECT, 'voglander-acceptance-ci');
const password=readFileSync(process.env.VOG_ACCEPTANCE_PASSWORD_FILE,'utf8').trim();
const browser=await chromium.launch({channel:'chrome'});
const u=(endpoint)=>new URL('/api/api/v1/lab/client/'+endpoint,site).pathname;
try{
 const p=await browser.newPage({viewport:{width:1440,height:1000}});
 await p.goto(site.href,{waitUntil:'domcontentloaded'});
 await p.getByRole('textbox',{name:'请输入用户名'}).fill('admin');
 await p.locator('input[type=password]').fill(password);
 const login=p.waitForResponse(r=>new URL(r.url()).pathname==='/api/auth/login');
 await p.getByRole('button',{name:'login',exact:true}).click();
 const result=await (await login).json();
 assert.equal(result.code,0);
 const auth={Authorization:'Bearer '+result.data.accessToken};
 await p.waitForURL(url=>!url.hash.startsWith('#/auth/'),{timeout:30000});
 await p.goto(new URL('/#/protocol-lab/gb28181',site).href,{waitUntil:'domcontentloaded'});
 await p.getByTestId('managed-gb-lab').waitFor({state:'visible',timeout:30000});
 assert.equal((await fetch(new URL(u('platform/timeline'),site))).status,403);
 const click=async (selector,endpoint,action)=>{
   const response=p.waitForResponse(r=>new URL(r.url()).pathname===u(endpoint)&&r.request().method()==='POST'&&(!action||r.request().postDataJSON()?.action===action),{timeout:20000});
   await selector.click();
   assert.ok([200,202].includes((await response).status()),endpoint+' rejected');
 };
 const testId=(id)=>p.getByTestId(id);
 const observed=async(...want)=>{
   const end=Date.now()+30000;
   let got=new Set();
   do{
     const res=await fetch(new URL(u('platform/timeline'),site),{headers:auth,signal:AbortSignal.timeout(5000)});
     assert.equal(res.status,200);
     const v=await res.json(); assert.equal(v.code,0);
     got=new Set(v.data.items.map(x=>x.topic));
     if(want.every(t=>got.has(t)))return;
     await new Promise(resolve=>setTimeout(resolve,300));
   }while(Date.now()<end);
   assert.fail('Missing confirmed SIP events: '+want.filter(n=>!got.has(n)).join(','));
 };
 await click(testId('managed-device-register'),'register');
 await observed('device.register','clientcmd.register.ok');
 await click(testId('managed-device-catalog'),'catalog/push');
 await click(testId('managed-device-keepalive'),'keepalive');
 await click(testId('managed-platform-catalog'),'platform/command','CATALOG');
 await observed('clientcmd.query.catalog');
 await click(testId('managed-ptz').getByRole('button',{name:'左',exact:true}),'platform/command','PTZ_LEFT');
 await observed('clientcmd.ptz');
 await click(testId('managed-platform-play'),'platform/command','PLAY');
 await p.waitForFunction(()=>{
   const v=document.querySelector('[data-testid="managed-preview"] video');
   return v && v.readyState>=HTMLMediaElement.HAVE_CURRENT_DATA&&v.videoWidth>0&&v.currentTime>0;
 },undefined,{timeout:45000});
 console.log('PASS isolated browser received and decoded actual FLV video');
 await click(testId('managed-platform-stop'),'platform/command','STOP');
 await p.locator('[data-testid="managed-preview"] video').waitFor({state:'detached'});
 await observed('clientcmd.bye');
 assert.equal((await fetch(new URL(u('platform/media.flv'),site),{headers:auth,signal:AbortSignal.timeout(8000)})).status,404);
 await click(testId('managed-device-unregister'),'unregister');
 console.log('PASS browser controls, both SIP directions, actual BYE and media release');
} finally {await browser.close()}
