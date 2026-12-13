'use strict'
const assert = require('node:assert/strict')
const fs = require('node:fs')
const sha = value => require('node:crypto').createHash('sha256').update(value).digest('hex')
const base = 'http://127.0.0.1:19091'

function reference(scenario, id) {
  assert.ok(Number.isSafeInteger(scenario) && scenario > 0, 'Missing scenario ID')
  assert.ok(typeof id === 'string' && /^[a-zA-Z0-9_-]+$/.test(id), 'Missing or malformed step ID')
  return `${scenario}/${id}`
}

function expectedRefs(refs) {
  const names = refs.map(s => reference(s.scenario, s.ref))
  assert.ok(names.length > 0 && names.length === new Set(names).size, 'Missing or duplicate step reference')
  assert.ok(refs.every(s => Number.isSafeInteger(s.tests) && s.tests > 0), 'Missing assertion count')
  return names
}

function compile(defs) {
  assert.deepEqual(defs.map(x => x.id), [9148642, 9148643, 9148644])
  const refs = []
  function convert(s, index, id) {
    const x = s.customHttpRequest
    assert.ok(s.type === 'customHttp' && s.disable === false && s.number === index + 1)
    assert.ok(x.path.startsWith('/') && !x.path.startsWith('//') && !x.path.includes('..'))
    assert.ok(['post', 'get', 'delete', 'put'].includes(x.method))
    assert.ok(['none', 'application/json'].includes(x.requestBody.type))
    assert.ok(!x.parameters.cookie.length && !x.parameters.path.length && !x.parameters.query.length)
    assert.ok(x.parameters.header.every(h => ['authorization', 'idempotency-key'].includes(h.name.toLowerCase())))
    const header = x.parameters.header.filter(h => h.enable).map(h => ({ key: h.name, value: h.value }))
    const request = { url: base + x.path, method: x.method.toUpperCase(), header }
    if (x.requestBody.type !== 'none') {
      header.push({ key: 'Content-Type', value: x.requestBody.type })
      request.body = { mode: 'raw', raw: x.requestBody.data }
    }
    const event = []
    for (const [action, processors] of [['prerequest', x.preProcessors], ['test', x.postProcessors]]) {
      for (const p of processors) {
        assert.ok(p.enable && p.type === 'customScript')
        event.push({ listen: action, script: { type: 'text/javascript', exec: [p.data] } })
      }
    }
    const tests = x.postProcessors.reduce((n, p) => n + (p.data.match(/pm\.test\(/g) || []).length, 0)
    refs.push({ scenario: id, ref: s.id, endpointId: s.endpointId, rule: s.mockId, tests })
    return { name: reference(id, s.id), request, event }
  }

  const collection = {
    info: { name: '287', schema: 'https://schema.getpostman.com/json/collection/v2.1.0/collection.json' },
    item: defs.map(d => ({ name: d.name, item: d.steps.map((s, i) => convert(s, i, d.id)) }))
  }
  assert.equal(expectedRefs(refs).length, 60)
  assert.equal(refs.reduce((n, step) => n + step.tests, 0), 228)
  return { collection, refs }
}

function executionReport(refs, run) {
  const expected = expectedRefs(refs)
  const known = new Set(expected)
  const observed = new Set()
  const executions = run.executions.map((e, i) => {
    // Only a real, approved Newman item name is evidence. Never use an array index as the observed identity.
    const observedRef = known.has(e.item?.name) ? e.item.name : null
    const unique = observedRef !== null && !observed.has(observedRef)
    if (unique) observed.add(observedRef)
    let code
    try { code = JSON.parse(Buffer.from(e.response?.stream || []).toString())?.code } catch {}
    const failed = (e.assertions || []).flatMap((a, j) =>
      (!a || a.error || a.skipped) ? [{ number: j + 1, assertion: a?.assertion }] : [])
    return {
      ...refs[i], expectedRef: expected[i] ?? null, observedRef, ordered: unique && expected[i] === observedRef,
      status: e.response?.code, code, skipped: Boolean(e.skipped), requestError: Boolean(e.requestError),
      assertions: e.assertions?.length || 0, failed
    }
  })
  const { requests, assertions } = run.stats
  const expectedAssertions = refs.reduce((n, item) => n + item.tests, 0)
  const orderVerified = observed.size === expected.length && executions.length === expected.length &&
    requests.total === expected.length && requests.pending === 0 && requests.failed === 0 &&
    executions.every(e => e.ordered && !e.skipped && !e.requestError &&
      Number.isInteger(e.status) && e.status >= 100 && e.status < 600)
  const assertionsVerified = assertions.total === expectedAssertions && assertions.pending === 0 &&
    assertions.failed === 0 && executions.every(e => e.assertions === e.tests && !e.failed.length)
  return {
    expected: expected.length, actual: executions.length, requestCount: requests.total, orderVerified,
    failures: run.failures.length, expectedAssertions, assertions: assertions.total, assertionsVerified, executions,
    passed: orderVerified && assertionsVerified && run.failures.length === 0
  }
}

// Compile the complete reviewed inventory first. A selected report can never pass for the full inventory.
function selectedRun(groups, selection) {
  const requested = selection.split(',')
  assert.ok(requested.every(x => ['9148642', '9148643'].includes(x)) &&
    requested.length === new Set(requested).size, 'Select unique active scenario IDs')
  const { collection, refs } = compile(groups)
  const includes = id => requested.includes(String(id))
  collection.item = collection.item.filter((_, i) => includes(groups[i].id))
  const selected = refs.filter(s => includes(s.scenario))
  assert.equal(selected.length, (includes(9148642) ? 30 : 0) + (includes(9148643) ? 15 : 0))
  assert.equal(selected.reduce((n, s) => n + s.tests, 0), (includes(9148642) ? 118 : 0) + (includes(9148643) ? 52 : 0))
  return {collection, refs: selected}
}

function main() {
  const newman = require('newman')
  const bytes = fs.readFileSync('/src.json')
  assert.equal(sha(bytes), process.env.INPUT_SHA)
  const loaded = JSON.parse(bytes)
  assert.equal(loaded.projectId, 6629203)
  assert.equal(loaded.branchId, 6336767)
  const { collection, refs } = selectedRun(loaded.pairedScenarios, process.env.VOG_PAIRED_SCENARIOS)
  newman.run({
    collection, environment: { values: [{ key: 'qaPassword', value: process.env.QA_PASSWORD, enabled: true }] },
    reporters: [], silent: true, timeout: 240000, timeoutRequest: 18000,
    timeoutScript: 7500, insecureFileRead: false, ignoreRedirects: true
  }, (error, summary) => {
    if (error || !summary?.run) throw Error('Newman failed before completion')
    const out = executionReport(refs, summary.run)
    console.log(JSON.stringify({ input: sha(bytes), selected: process.env.VOG_PAIRED_SCENARIOS, newman: require('newman/package.json').version, ...out }, null, 2))
    if (!out.passed) process.exitCode = 1
  })
}

if (require.main === module) main()
module.exports = { compile, selectedRun, executionReport, reference }
