// External camera only. Wait before the unaltered Newman prerequest script.
const fs = require('node:fs')
const path = require('node:path')
const {performance} = require('node:perf_hooks')
const {O_RDONLY, O_NOFOLLOW} = fs.constants
const sleeper = new Int32Array(new SharedArrayBuffer(4))
function waitForCamera(root = '/camera-only', timeoutMs = 15000) {
  const start = performance.now()
  const info = {step:103,timeoutMs,elapsedMs:0,polls:0,bytes:0,mp4Header:false,ready:false,reason:'timeout'}
  while (performance.now()-start < timeoutMs) {
    info.polls++
    let fd
    try {
      const files = fs.readdirSync(root,{withFileTypes:true})
        .filter(e=>e.isFile() && /^\.recording-[0-9]+\.mp4$/.test(e.name))
      if (files.length>1) {info.reason='ambiguous';break}
      if (files.length===1) {
        fd = fs.openSync(path.join(root,files[0].name),O_RDONLY|O_NOFOLLOW)
        const stat=fs.fstatSync(fd)
        if (!stat.isFile()) {info.reason='notFile';break}
        info.bytes=stat.size
        const header=Buffer.alloc(8)
        info.mp4Header=stat.size>=8&&fs.readSync(fd,header,0,8,0)===8&&header.toString('ascii',4,8)==='ftyp'
        if (info.mp4Header && performance.now()-start < timeoutMs) {
          info.ready=true
          info.reason='observed'
          break
        }
      }
    } catch (e) {
      if (e.code!=='ENOENT') {info.reason='readError';break}
    } finally {if(fd!==undefined)fs.closeSync(fd)}
    const left = timeoutMs-(performance.now()-start)
    if (left>0)Atomics.wait(sleeper,0,0,Math.min(100,left))
  }
  info.elapsedMs=Math.round(performance.now()-start)
  return info
}
module.exports=waitForCamera
