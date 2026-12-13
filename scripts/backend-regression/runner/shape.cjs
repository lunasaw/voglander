// Emit type information only. Never copy raw payload, request values or credentials.
function recordShape287(exec) {
  const out = new Map()
  const see = (path, type) => {
    if (!out.has(path)) out.set(path,new Set())
    out.get(path).add(type)
  }
  const scan = (v, path, level=0) => {
    if (level > 16) return see(path,'nested')
    if (v === null) return see(path,'null')
    if (Array.isArray(v)) {
      see(path,'array')
      for (const row of v) scan(row,path+'[]',level+1)
      return
    }
    if (typeof v === 'object') {
      see(path,'object')
      for (const k of Object.keys(v)) {
        const key=/^[A-Za-z_][\w-]{0,54}$/.test(k)&&!/[0-9a-fA-F]{12}/.test(k)?k:'*'
        scan(v[k],path+'.'+key,level+1)
      }
      return
    }
    see(path,Number.isInteger(v)?'integer':typeof v)
  }
  const stream = exec.response?.stream
  const bytes=Buffer.from(stream?.data??stream??[])
  try {
    const data=JSON.parse(bytes.toString('utf8'))
    scan(data,'$')
  } catch {see('$',bytes.length?'non-json':'empty')}
  try {
    const raw = exec.request?.body?.raw
    if(typeof raw==='string'&&raw)scan(JSON.parse(raw),'request')
  } catch {see('request','non-json')}
  return Object.fromEntries(Array.from(out).sort(([a],[b])=>a.localeCompare(b)).map(([k,v])=>[k,[...v].sort()]))
}
