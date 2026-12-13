import assert from 'node:assert/strict';

// Registration is an admin action independent of the optional analytics service.
export function checkPluginMenu(menus) {
  const entries = menus.filter(item => item.path === '/synthetic-vision/plugins');
  assert.equal(entries.length, 1, 'one top-level admin plugin entry');
  assert.ok(entries[0].meta, 'plugin menu metadata');
  assert.equal(entries[0].meta.badge ?? null, null, 'registration must stay available');
}
