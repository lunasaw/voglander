import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';
import {resolve,join} from 'node:path';
import {pathToFileURL} from 'node:url';

const dir=resolve(process.argv[2]||'');
const source=process.env.PLAYWRIGHT_CORE_PATH;
if(!source || !process.argv[2]) throw new Error('usage: PLAYWRIGHT_CORE_PATH=/path/to/playwright-core/index.mjs node browser-check.mjs <acceptance-dir>');
const {chromium}=await import(pathToFileURL(resolve(source)));
const report=JSON.parse(await readFile(join(dir,'acceptance.json'),'utf8'));
const assets=new Map();
let ranged=0;
for(let i=0;i<report.matrix.length;i++){
  const row=report.matrix[i];
  if(!/^fixture\.(person|face)-shape$/.test(row.detector)||!['online-paced-mpegts','offline-mp4'].includes(row.input)) throw new Error('unsupported fixture');
  const local=join(dir,row.detector+'_'+row.input);
  assets.set('/'+i+'.mp4',['video/mp4',await readFile(join(local,'archive.mp4'))]);
  assets.set('/'+i+'.png',['image/png',await readFile(join(local,'hit.png'))]);
}
const server=createServer((req,res)=>{
  if(req.url==='/'){
    res.setHeader('Content-Type','text/html;charset=UTF-8');
    res.end('<!doctype html><meta charset="UTF-8"><video muted controls preload="metadata"></video>');
    return;
  }
  const asset=assets.get(req.url);
  if(!asset || !['GET','HEAD'].includes(req.method)){res.writeHead(404).end();return;}
  const [type,body]=asset;
  res.setHeader('Content-Type',type);
  res.setHeader('Accept-Ranges','bytes');
  const match=/^bytes=(\d+)-(\d*)$/.exec(req.headers.range||'');
  if(match){
    const start=Number(match[1]),end=match[2]?Math.min(body.length-1,Number(match[2])):body.length-1;
    if(start>=body.length||start>end){res.writeHead(416,{'Content-Range':'bytes */'+body.length}).end();return;}
    ranged++;
    res.writeHead(206,{'Content-Range':`bytes ${start}-${end}/${body.length}`,'Content-Length':end-start+1});
    res.end(req.method==='HEAD'?undefined:body.subarray(start,end+1));
  } else {res.setHeader('Content-Length',body.length);res.end(req.method==='HEAD'?undefined:body);}
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
let browser;
try{
  browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH||'/usr/bin/chromium',headless:true,args:['--no-sandbox']});
  const page=await browser.newPage();
  await page.goto('http://127.0.0.1:'+server.address().port);
  for(let i=0;i<report.matrix.length;i++){
    const evidence=report.matrix[i].evidence;
    const metrics=await page.evaluate(async ({i,offset})=>{
      const video=document.querySelector('video');
      const next=(obj,name)=>new Promise((resolve,reject)=>{
        const timer=setTimeout(()=>reject(new Error('timed out '+name)),5000);
        obj.addEventListener(name,()=>{clearTimeout(timer);resolve();},{once:true});
        obj.addEventListener('error',()=>{clearTimeout(timer);reject(new Error('media load failed'));},{once:true});
      });
      const loaded=next(video,'loadedmetadata');video.src='/'+i+'.mp4';await loaded;
      const seek=next(video,'seeked');video.currentTime=offset;await seek;
      const canvas=document.createElement('canvas');canvas.width=video.videoWidth;canvas.height=video.videoHeight;
      const ctx=canvas.getContext('2d');ctx.drawImage(video,0,0);
      const actual=ctx.getImageData(0,0,canvas.width,canvas.height).data;
      const img=new Image();const stillLoaded=next(img,'load');img.src='/'+i+'.png';await stillLoaded;
      ctx.drawImage(img,0,0);
      const expected=ctx.getImageData(0,0,canvas.width,canvas.height).data;
      let diff=0;
      for(let k=0;k<actual.length;k++) if(k%4!==3)diff+=Math.abs(actual[k]-expected[k]);
      const actualTime=video.currentTime; await video.play();
      await new Promise(resolve=>setTimeout(resolve,240)); video.pause();
      return {actualTime,duration:video.duration,width:video.videoWidth,height:video.videoHeight,
        meanAbsRgb:diff/(actual.length*.75),playedPastHit:video.currentTime>actualTime+.04};
    },{i,offset:evidence.frameOffsetMs/1000});
    if(Math.abs(metrics.actualTime-2.3)>.035||metrics.width!==224||metrics.height!==144||metrics.meanAbsRgb>5||!metrics.playedPastHit)
      throw new Error('seek/playback failed '+JSON.stringify(metrics));
    console.log(report.matrix[i].input,report.matrix[i].detector,JSON.stringify(metrics));
  }
  if(ranged<4)throw new Error('browser did not send range requests for every archive');
  console.log('4/4 isolated Chromium archives seek and play; range responses:',ranged);
}finally{if(browser)await browser.close();await new Promise(resolve=>server.close(resolve));}
