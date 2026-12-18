'use strict'
const assert = require('node:assert/strict')
const { test } = require('node:test')
const { reference, executionReport } = require('./report.cjs')

// Metadata only. No business requests, responses, credentials or executable Apifox scripts.
function fixture() {
  const refs = ['a', 'b', 'c'].map(ref => ({ scenario: 7, ref, tests: 2 }))
  const executions = refs.map(({ scenario, ref }) => ({
    item: { name: reference(scenario, ref) },
    response: { code: 204 },
    assertions: [{}, {}]
  }))
  const stats = { requests: { total: 3, pending: 0, failed: 0 }, assertions: { total: 6, pending: 0, failed: 0 } }
  return { refs, run: { executions, stats, failures: [] } }
}

test('each observed item corresponds to a unique scenario and step', () => {
  const { refs, run } = fixture()
  const result = executionReport(refs, run)
  assert.equal(result.passed, true)
  assert.deepEqual(result.executions.map(x => x.observedRef), ['7/a', '7/b', '7/c'])
  assert.ok(result.executions.every(x => x.ordered))
})

test('two requests with the same assertion count cannot trade places', () => {
  const { refs, run } = fixture()
  run.executions.reverse()
  const result = executionReport(refs, run)
  assert.equal(result.actual, result.expected)
  assert.equal(result.assertions, result.expectedAssertions)
  assert.equal(result.executions[0].observedRef, '7/c')
  assert.deepEqual(result.executions.map(x => x.ordered), [false, true, false])
  assert.equal(result.orderVerified, false)
  assert.equal(result.passed, false)
})

for (const [name, mutate] of [
  ['missing execution', r => r.executions.pop()],
  ['extra execution', r => r.executions.push(r.executions[0])],
  ['duplicate execution', r => { r.executions[1] = r.executions[0] }],
  ['empty item name', r => { r.executions[1].item.name = ' ' }],
  ['absent item name', r => { delete r.executions[1].item.name }],
  ['missing item', r => { delete r.executions[1].item }],
  ['unrecognized item', r => { r.executions[1].item.name = '7/other' }],
  ['wrong request total', r => { r.stats.requests.total-- }],
  ['skipped item', r => { r.executions[0].skipped = true }],
  ['request error', r => { r.executions[0].requestError = true }],
  ['no response', r => { delete r.executions[1].response }],
  ['skipped assertion', r => { r.executions[0].assertions[0].skipped = true }],
  ['failed assertion', r => { r.executions[0].assertions[0].error = true }],
  ['missing assertion', r => { r.executions[1].assertions.pop() }],
  ['pending request', r => { r.stats.requests.pending++ }],
  ['failed request', r => { r.stats.requests.failed++ }],
  ['invalid status', r => { r.executions[0].response.code = 600 }],
  ['shifted assertion counts', r => { r.executions[0].assertions.push(r.executions[1].assertions.pop()) }],
  ['pending assertion', r => { r.stats.assertions.pending++ }],
  ['wrong assertion total', r => { r.stats.assertions.total++ }],
  ['Newman failure', r => { r.failures.push({}) }]
]) {
  test('reject ' + name, () => {
    const { refs, run } = fixture()
    mutate(run)
    assert.equal(executionReport(refs, run).passed, false)
  })
}

test('a nameless or duplicate source cannot serve as the expectation', () => {
  const { refs, run } = fixture()
  for (const name of [null, undefined, '', ' ', 'a/b']) assert.throws(() => reference(7, name))
  assert.throws(() => reference(undefined, 'a'))
  refs[1].ref = refs[0].ref
  assert.throws(() => executionReport(refs, run))
})
