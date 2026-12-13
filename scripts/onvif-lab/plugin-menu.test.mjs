import assert from 'node:assert/strict';
import test from 'node:test';
import { checkPluginMenu } from './plugin-menu.mjs';

const entry = { path: '/synthetic-vision/plugins', meta: { badge: null } };
test('the admin plugin control remains available even with the optional service off', () => {
  checkPluginMenu([entry]);
  checkPluginMenu([{ path: entry.path, meta: {} }]);
  for (const menus of [[], [entry, entry], [{children: [entry]}],
    [{ ...entry, meta: { badge: '未启用' } }]]) {
    assert.throws(() => checkPluginMenu(menus), assert.AssertionError);
  }
});
