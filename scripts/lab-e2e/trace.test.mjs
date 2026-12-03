import test from 'node:test';
import assert from 'node:assert/strict';
import {diagnose} from '../../voglander-web/src/main/resources/static/lab-e2e/trace.mjs';

test('a successful SIP answer without incoming RTP is a media-stage failure', () => {
  assert.equal(diagnose({sip: true}), 'NO_RTP');
});
test('binding a port does not prove incoming media', () => {
  assert.equal(diagnose({sip: true, rtp: false}), 'NO_RTP');
});
test('active flow does not prove decoding or rendering', () => {
  assert.equal(diagnose({sip: true, rtp: true, ready: true}), 'NO_FRAME');
});
test('distinguish absent signaling and absent stream registration', () => {
  assert.equal(diagnose({}), 'NO_SIP_ANSWER');
  assert.equal(diagnose({sip: true, rtp: true}), 'NO_ZLM_STREAM');
});
test('success requires an actual rendered frame and a registered stream', () => {
  assert.notEqual(diagnose({frame: true}), 'FIRST_FRAME');
  assert.equal(diagnose({sip: true, rtp: true, ready: true, frame: true}), 'FIRST_FRAME');
});
