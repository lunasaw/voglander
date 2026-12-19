'use strict'
const assert = require('node:assert/strict')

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

function executionReport(refs, run) {
  const expected = expectedRefs(refs)
  const known = new Set(expected)
  const observed = new Set()
  const executions = run.executions.map((e, i) => {
    // Only a real, approved Newman item name is evidence. Never use an array index as the observed identity.
    const observedRef = known.has(e.item?.name) ? e.item.name : null
    const unique = observedRef !== null && !observed.has(observedRef)
    if (unique) observed.add(observedRef)
    const failed = (e.assertions || []).flatMap((a, j) =>
      (!a || a.error || a.skipped) ? [j + 1] : [])
    return {
      ...refs[i], expectedRef: expected[i] ?? null, observedRef, ordered: unique && expected[i] === observedRef,
      status: e.response?.code, skipped: Boolean(e.skipped), requestError: Boolean(e.requestError),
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

module.exports = {executionReport, reference}
