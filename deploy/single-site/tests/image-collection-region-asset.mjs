import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';

const site=new URL(process.env.VOG_E2E_URL);
assert.equal(site.hostname,'127.0.0.1');
assert.equal(process.env.VOG_E2E_SYNTHETIC,'1');
const password=fs.readFileSync(process.env.VOG_E2E_PASSWORD_FILE,'utf8').trim();
let bearer;
const url=path=>site.origin+'/api'+path;
const headers=()=>({'content-type':'application/json',...(bearer?{Authorization:bearer}:{})});
async function call(method,path,data){
    const r=await fetch(url(path),{method,headers:headers(),...(data?{body:JSON.stringify(data)}:{}),signal:AbortSignal.timeout(12000)});
    if ([502,503,504].includes(r.status)) {
        const error=new Error(`upstream HTTP ${r.status}`);
        error.name='TemporaryGatewayError';
        throw error;
    }
    assert.equal(r.status,200,path);
    const j=await r.json();assert.equal(j.code,0,path);
    return j.data;
}
const signed=await call('POST','/auth/login',{username:'admin',password});
bearer='Bearer '+signed.accessToken;
const scoped=await call('POST','/api/v1/image-collection-tasks/getPage?page=1&size=50',{
    regionCode:'440100',regionVersion:process.env.VOG_E2E_REGION_VERSION
});
const matching=scoped.items.filter(t=>String(t.name??t.taskName??'').startsWith('SYNTHETIC region acceptance'));
assert.equal(matching.length,1,'a cold fixture must contain exactly one browser-created task');
const [task]=matching;
assert(task.taskId,'cannot resolve the browser-created synthetic task');
let selected;
let pollAttempts=0;
let temporaryErrors=0;
const pollDeadline=Date.now()+135_000;
while (Date.now()<pollDeadline) {
    pollAttempts++;
    try {
        const assets=await call('POST','/api/v1/images/getPage?page=1&size=10',{sourceTaskId:task.taskId});
        selected=assets.items[0];
        if (selected?.assetId) break;
    } catch(error) {
        if (!['TimeoutError','TemporaryGatewayError'].includes(error.name)) throw error;
        temporaryErrors++;
        console.warn('Image query temporarily unavailable: '+error.name+' at poll '+pollAttempts);
    }
    await sleep(3000);
}
console.log(JSON.stringify({imageQueryAttempts:pollAttempts,imageQueryTemporaryErrors:temporaryErrors}));
if (!selected?.assetId) {
    try {
        const latest=await call('POST','/api/v1/image-collection-tasks/getPage?page=1&size=50',{
            regionCode:'440100',regionVersion:process.env.VOG_E2E_REGION_VERSION
        });
        const current=latest.items.find(item=>item.taskId===task.taskId);
        console.error('Capture state at deadline:',JSON.stringify({
            state:current?.state??'MISSING',successCount:current?.successCount??null,
            failedCount:current?.failedCount??null,hasResult:!!current?.resultRefId,
            failureCode:/^[A-Z0-9_:-]{1,96}$/.test(current?.lastFailureCode??'')?current.lastFailureCode:null,
        }));
    } catch(error) {
        console.error('Task status query also unavailable at deadline:',error.name);
    }
}
assert(selected?.assetId,'task existed but no downloadable image was produced');
const content=await fetch(url('/api/v1/images/'+encodeURIComponent(selected.assetId)+'/content'),{headers:headers(),signal:AbortSignal.timeout(12000)});
assert.equal(content.status,200);
const bytes=new Uint8Array(await content.arrayBuffer());
assert(bytes.length>=64,'empty or truncated asset');
const png=bytes[0]===137 && bytes[1]===80 && bytes[2]===78 && bytes[3]===71;
const jpeg=bytes[0]===255 && bytes[1]===216 && bytes[2]===255;
assert(png || jpeg,'download does not contain a JPEG or PNG header');
assert.equal(process.env.VOG_E2E_DECODER_CONTAINER,'voglander-image-ci-backend-1');
const decoded=spawnSync('docker',['exec','-i',process.env.VOG_E2E_DECODER_CONTAINER,
    'ffmpeg','-hide_banner','-loglevel','error','-xerror','-i','pipe:0',
    '-frames:v','1','-f','framemd5','pipe:1'],{input:bytes,encoding:'utf8',timeout:15000});
assert.ifError(decoded.error);
assert.equal(decoded.status,0,'the downloaded image must be decodable');
assert.match(decoded.stdout,/^\s*0\s*,[^\n]*,[ ]*[a-f0-9]{32}\s*$/m,'decoder did not produce a frame');
console.log('PASS browser-created synthetic task produced a downloadable, decodable image');
