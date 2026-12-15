import assert from 'node:assert/strict';
import { workspaceSnapshot, restorePublicWorkspace, normalizeShortcuts, shortcutAction } from './static/modules/reader_workspace.mjs';

const first = { id: 'one', title: 'No title persisted' };
const second = { id: 'two' };
const privateItem = { id: 'private', vaulted: true };
const peer = { id: 'peer' };
const snapshot = workspaceSnapshot([{ item: first }, { item: privateItem }, { item: second }, { item: peer, peer: {} }], 'private');
assert.deepEqual(snapshot, { ids: ['one', 'two'], active: 'two' });
assert.deepEqual(restorePublicWorkspace({ ids: ['one', 'unknown', 'private'], active: 'unknown' },
  new Map([['one', first], ['private', privateItem]])), { items: [first], active: first });
const values = normalizeShortcuts({ open: 'Ctrl+Alt+O', close: 'Ctrl+K', refresh: '' });
assert.equal(shortcutAction({ key: 'o', ctrlKey: true, altKey: true }, values), 'open');
assert.equal(shortcutAction({ key: 'o', ctrlKey: true, altKey: true, shiftKey: true }, values), 'open');
assert.equal(shortcutAction({ key: 'w', ctrlKey: true }, values), 'close');
assert.equal(shortcutAction({ key: 'r', ctrlKey: true }, values), null);
assert.equal(shortcutAction({ key: 'F11' }, values), 'fullscreen');
assert.equal(shortcutAction({ key: 'w', ctrlKey: true, isComposing: true }, values), null);
console.log('WORKSPACE_PREFS_OK');
