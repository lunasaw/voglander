// Requires an isolated Lab with synthetic main=person and sub=empty video on the configured media node.
// Supply an existing authenticated operator token in VOG_ONVIF_LAB_TOKEN. Never prints it.
import assert from 'node:assert/strict';

const address = new URL(process.env.VOG_ONVIF_LAB_URL || 'http://127.0.0.1:18181');
assert.equal(address.hostname, '127.0.0.1', 'Refusing to test anything except local loopback');
assert.equal(address.protocol, 'http:');
assert.equal(address.pathname, '/');
assert.ok(!address.username && !address.password && !address.search && !address.hash);
const token = process.env.VOG_ONVIF_LAB_TOKEN;
assert.ok(token, 'Set VOG_ONVIF_LAB_TOKEN to a dedicated authenticated Lab operator token');
const root = '/api/v1/onvif';

async function api(route, method = 'GET') {
  const response = await fetch(new URL(root + route, address), {
    method,
    headers: { Authorization: `Bearer ${token}` },
    redirect: 'error',
    signal: AbortSignal.timeout(25_000),
  });
  assert.equal(response.status, 200, `${method} ${route} rejected`);
  const payload = await response.json();
  assert.equal(payload.code, 0, `${method} ${route} failed`);
  return payload.data;
}

const knownBefore = (await api('/devices')).map(({ id }) => id).sort();
const before = await api('/lab/server');
assert.ok(before.configured, 'Lab Server is not configured');
assert.ok(!before.running, 'Refusing to interrupt or reuse an existing Lab simulator session');
assert.equal((await api('/lab/person')).enabled, true, 'Lab detection disabled or misconfigured');
let started = false;
try {
  const state = await api('/lab/server', 'POST');
  started = state.owned;
  assert.ok(state.running && state.owned, 'Lab simulator is not owned by test operator');
  assert.equal((await api('/lab/person')).owned, true);
  for (const [sub, verdict] of [[false, 'HIT'], [true, 'MISS']]) {
    const result = await api(`/lab/person?substream=${sub}`, 'POST');
    assert.equal(result.verdict, verdict);
    assert.ok(Number.isFinite(Date.parse(result.capturedAt)));
    assert.ok(!result.still && !result.clip && !result.evidence && !result.deviceId, 'Lab response contains durable evidence or device identifiers');
    if (verdict === 'HIT') {
      assert.ok(result.score >= .4 && result.score <= 1);
      assert.ok(result.box.width > 0 && result.box.height > 0);
    } else {
      assert.ok(!result.score && !result.box, 'MISS must not expose a detection');
    }
    console.log(JSON.stringify({ stream: sub ? 'sub' : 'main', verdict: result.verdict, score: result.score ?? null }));
  }
  assert.deepEqual((await api('/devices')).map(({ id }) => id).sort(), knownBefore, 'Lab mutated the enrolled ONVIF device list');
} finally {
  if (started) await api('/lab/server', 'DELETE');
}
