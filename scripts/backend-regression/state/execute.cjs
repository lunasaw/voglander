'use strict'
const fs = require('node:fs')
const {execFileSync} = require('node:child_process')
const assert = require('node:assert/strict')
const newman = require('newman')
const {executionReport} = require('/suite/paired-newman/execute.cjs')
const {steps, reads} = JSON.parse(fs.readFileSync('/selection.json'))
const refs = steps.map(s => ({scenario: s.scenario, ref: s.name.split('/')[1], tests: s.tests,
  requestId: s.requestId, position: s.position, fingerprint: s.fingerprint}))
const envVar = ['qaPassword', 'qaCameraPassword', 'mapSecA', 'mapSecB', 'mapRoute']
  .filter(key => process.env[key]).map(key => ({key, value: process.env[key]}))

// The parent snapshots disposable state at BOTH boundaries. Do not let the next item run early.
function barrier(phase, name, facts) {
  fs.writeSync(1, JSON.stringify({phase, name, facts}) + '\n')
  const reply = Buffer.alloc(1)
  assert.equal(fs.readSync(0, reply, 0, 1, null), 1)
  assert.equal(reply[0], 43)
}

// Reuse only verified GET templates. Secrets remain in this network namespace.
function read(key, auth, id) {
  const target = reads[key].replace('{{onCam}}', id || '')
  const bytes = execFileSync(process.execPath, ['-e', `
    const [url, Authorization] = JSON.parse(require('fs').readFileSync(0))
    fetch(url, {headers:{Authorization}, redirect:'error', signal:AbortSignal.timeout(6000)})
      .then(async res => console.log(JSON.stringify([res.status, await res.json()])))
      .catch(() => process.exit(1))
  `], {input: JSON.stringify([target, auth]), timeout: 9000})
  return JSON.parse(bytes)
}

let inspector
function runtimeDigest(position) {
  const key = position === 9 ? 'pushConfig' : position < 13 ? 'pushStatus' : 'labConfig'
  assert.ok(inspector)
  const [status, r] = read(key, inspector)
  assert.ok(status === 200 && r.code === 0 && r.data && typeof r.data === 'object')
  return require('node:crypto').createHash('sha256').update(JSON.stringify(r.data)).digest('hex')
}

let refreshed
function factsFor(s, args) {
  let response
  try { response = args.response.json() } catch {}
  const {scenario: id, position: p} = s
  const path = args.request.url.getPath()
  const auth = args.request.headers.get('Authorization')
  const data = response?.data
  if (id === 9147883 || id === 9147884) {
    return {body: JSON.parse(args.request.body?.raw || 'null'), id: path.split('/').at(-1), data}
  }
  if (id === 9147888) {
    if (p === 4) {
      refreshed = 'Bearer ' + data?.data
      const [status, r] = read('codes', refreshed)
      return {rotated: !!data?.data && refreshed !== auth, usable: status === 200 && r.code === 0 && Array.isArray(r.data)}
    }
    const [status, r] = read('codes', refreshed)
    refreshed = undefined
    return {revoked: status === 200 && r.code === 500 && r.data == null}
  }
  if (id === 9147887 && [12, 13, 15].includes(p)) {
    const [status, r] = read(p === 12 ? 'pushConfig' : 'pushStatus', auth)
    return {ok: status === 200 && r.code === 0, sameConfig: JSON.stringify(r.data) === JSON.stringify(data),
      state: r.data?.state}
  }
  if (id === 9148025) {
    const camera = path.split('/').at(-3)
    assert.match(camera, /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i)
    const [status, r] = read('presence', auth, camera)
    return {sameProbe: status === 200 && r.code === 0 && r.data?.state === 'online' &&
      r.data.lastSeenAt === data?.checkedAt && r.data.failedProbes === 0}
  }
  if (id === 9148101) {
    const [status, r] = read('route', auth)
    return {configured: status === 200 && r.code === 0 && r.data?.configured === true &&
      !JSON.stringify(r).includes(process.env.mapRoute)}
  }
  if (id === 9147926 && [4, 6].includes(p)) {
    const [status, r] = read('server', auth)
    return {stopped: status === 200 && r.code === 0 && r.data?.running === false}
  }
  if (id === 9147993 && p === 4) return JSON.parse(args.request.body.raw)
  if (id === 9147966) return {webKey: JSON.parse(args.request.body.raw).webKey}
  if (id === 9148021) return {stream: p === 7 ? JSON.parse(args.request.body.raw).streamId : path.split('/').at(-2)}
  if (path.endsWith('/grant')) return {noTicket: data == null && !/ticket|accessToken|refreshToken/i.test(args.response.text())}
  return {}
}

const runner = newman.run({
  collection: {info: {name: '287-state', schema: 'https://schema.getpostman.com/json/collection/v2.1.0/collection.json'},
    item: steps.map(({name, request, event}) => ({name, request, event}))},
  envVar, silent: true, reporters: [], timeoutRequest: 25000, timeoutScript: 12000,
  ignoreRedirects: true, insecureFileRead: false
}, (error, summary) => {
  if (error || !summary?.run) throw Error('Newman failed')
  const report = executionReport(refs, summary.run)
  console.log(JSON.stringify({phase: 'done', report}))
  if (!report.passed) process.exitCode = 1
})
runner.on('beforeItem', (err, args) => {
  assert.ifError(err)
  const s = steps[args.cursor.position]
  assert.equal(args.item.name, s.name)
  if (s.scenario === 9148029 && s.position === 12) {
    assert.ok(require('/suite/runner/kits/onvif/probe.cjs')().ready, 'Camera not ready')
  }
})
for (const event of ['beforeRequest', 'request']) {
  runner.on(event, (err, args) => {
    assert.ifError(err)
    const s = steps[args.cursor.position]
    assert.equal(args.item.name, s.name)
    if (s.scenario === 9147856 && event === 'request') {
      inspector = s.position === 1 ? 'Bearer ' + args.response.json().data.accessToken : undefined
    }
    if (!s.observe && !(s.scenario === 9147888 && s.position === 6)) return
    const facts = event === 'request' ? factsFor(s, args) : {}
    if (s.scenario === 9147859) {
      assert.ok(!args.request.headers.has('Authorization'))
      if (s.position >= 9) facts.runtime = runtimeDigest(s.position)
    }
    barrier(event, s.name, facts)
  })
}
