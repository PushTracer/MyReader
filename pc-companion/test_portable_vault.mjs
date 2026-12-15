// Run with Node 22+ and the synthetic android.mrb produced by PortableVaultTest.
import './static/vault_crypto.js';
import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';

const C = globalThis.MyReaderVaultCrypto;
const key = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
const password = 'test-only-口令';
const portable = await readFile(process.argv[2]);
const { blob, meta } = await C.restorePortable(portable, key, password, () => true);
assert.equal(meta.title, '测试 📖');
assert.equal(meta.progress, .5);
assert.equal(meta.lastPosition, 3);
assert.equal(meta.totalUnits, 6);
const plain = await C.decryptArrayBuffer(await blob.arrayBuffer(), key);
assert.deepEqual(new Uint8Array(await plain.arrayBuffer()), Uint8Array.from({ length: 131073 }, (_, i) => i % 211));
await assert.rejects(C.restorePortable(portable, key, 'wrong', () => true));
await assert.rejects(C.restorePortable(portable.subarray(0, -1), key, password, () => true));
await assert.rejects(C.restorePortable(Buffer.concat([portable, Buffer.from([0])]), key, password, () => true));
const changed = Buffer.from(portable);
changed[changed.length - 1] ^= 1;
await assert.rejects(C.restorePortable(changed, key, password, () => true));
await assert.rejects(C.restorePortable(portable, key, password, () => false));
console.log('ANDROID_TO_WINDOWS_OK');
const source = await C.encryptBlob(new Blob([new TextEncoder().encode('desktop sample')]), key);
globalThis.fetch = async (_, options) => {
  const [, start, end] = /bytes=(\d+)-(\d+)/.exec(options.headers.Range);
  return new Response(source.slice(Number(start), Number(end) + 1), {
    status: 206, headers: { 'Content-Range': 'bytes ' + start + '-' + end + '/' + source.size }
  });
};
const output = await C.exportPortable('synthetic', key, password, meta, () => true);
await writeFile(process.argv[3], new Uint8Array(await output.arrayBuffer()));
console.log('WINDOWS_FIXTURE_OK');
