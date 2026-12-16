import assert from 'node:assert/strict';
import { applySmartShelf, seriesVolume } from './static/modules/smart_shelf.mjs';

assert.deepEqual(seriesVolume('算法 第十二卷'), { name: '算法', number: 12 });
assert.deepEqual(seriesVolume('Atlas Vol. 2'), { name: 'Atlas', number: 2 });
assert.equal(seriesVolume('年度总结 2026'), null);
assert.equal(seriesVolume('Atlas Part 0'), null);
const now = 2_000_000_000;
const shelf = [
  { title: 'Atlas Vol. 10', mediaType: 'PDF', folderTag: '研究', createdAt: 10, lastOpenedAt: 10, progress: 0 },
  { title: '独立作品', mediaType: 'TEXT', folderTag: 'Subscriptions', createdAt: now - 1000, lastOpenedAt: now - 1000, progress: 0 },
  { title: 'Atlas Vol. 2', mediaType: 'PDF', folderTag: '研究', createdAt: 10, lastOpenedAt: 12, progress: 0.6 },
  { title: 'Atlas Vol. 3', mediaType: 'PDF', folderTag: '另一套', createdAt: 10, lastOpenedAt: 20, progress: 1 },
];
assert.deepEqual(applySmartShelf(shelf, 'series').map(row => row.title), ['Atlas Vol. 2', 'Atlas Vol. 10']);
assert.deepEqual(applySmartShelf(shelf, 'active'), [shelf[2]]);
assert.deepEqual(applySmartShelf(shelf, 'downloaded'), [shelf[1]]);
assert.deepEqual(applySmartShelf(shelf, 'new', now), [shelf[1]]);
assert.equal(shelf.length, 4);
console.log('SMART_SHELF_OK');
