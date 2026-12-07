importScripts('/static/vault_crypto.js');

const VAULT_STREAMS = new Map();
const MAX_RANGE_WINDOW = 2 * 1024 * 1024;

self.addEventListener('install', () => {
  self.skipWaiting();
});

self.addEventListener('activate', (event) => {
  event.waitUntil(self.clients.claim());
});

self.addEventListener('message', (event) => {
  const data = event.data || {};
  const port = event.ports && event.ports[0];
  if (data.type === 'REGISTER_STREAM') {
    VAULT_STREAMS.set(String(data.itemId), {
      key: data.key,
      blobUrl: data.blobUrl,
      header: data.header,
      lanAuth: data.lanAuth,
      expiresAt: data.expiresAt,
      mimeType: data.mimeType || 'video/mp4'
    });
    if (port) port.postMessage({ ok: true });
  } else if (data.type === 'UNREGISTER_STREAM') {
    VAULT_STREAMS.delete(String(data.itemId));
    if (port) port.postMessage({ ok: true });
  } else if (data.type === 'VAULT_LOCK') {
    VAULT_STREAMS.clear();
    if (port) port.postMessage({ ok: true });
  }
});

function parseHttpRange(rangeHeader, totalLength) {
  if (!rangeHeader || !rangeHeader.startsWith('bytes=')) {
    const end = totalLength === 0 ? -1 : Math.min(totalLength - 1, MAX_RANGE_WINDOW - 1);
    return { partial: false, start: 0, end };
  }
  const spec = rangeHeader.slice(6).split(',')[0].trim();
  const dash = spec.indexOf('-');
  if (dash < 0) return null;
  const startStr = spec.slice(0, dash).trim();
  const endStr = spec.slice(dash + 1).trim();
  let start;
  let end;
  if (!startStr && endStr) {
    const suffix = Number(endStr);
    if (!Number.isFinite(suffix) || suffix <= 0) return null;
    start = Math.max(0, totalLength - suffix);
    end = totalLength - 1;
  } else {
    start = Number(startStr);
    if (!Number.isFinite(start) || start < 0) return null;
    end = endStr ? Math.min(totalLength - 1, Number(endStr)) : Math.min(totalLength - 1, start + MAX_RANGE_WINDOW - 1);
  }
  if (totalLength > 0 && (start >= totalLength || start > end)) return null;
  if (end - start + 1 > MAX_RANGE_WINDOW) {
    end = start + MAX_RANGE_WINDOW - 1;
  }
  return { partial: true, start, end };
}

async function handleVaultStream(itemId, request) {
  const entry = VAULT_STREAMS.get(itemId);
  if (!entry) {
    return new Response('Vault stream locked', { status: 403, headers: { 'Cache-Control': 'no-store' } });
  }
  const C = self.MyReaderVaultCrypto;
  const { key, blobUrl, header, mimeType, lanAuth, expiresAt } = entry;
  if (expiresAt && Date.now() >= expiresAt) {
    VAULT_STREAMS.delete(itemId);
    return new Response(null, { status: 403 });
  }
  const total = header.plaintextLength;

  const parsedRange = parseHttpRange(request.headers.get('Range'), total);
  if (!parsedRange) {
    return new Response(null, {
      status: 416,
      headers: { 'Content-Range': `bytes */${total}`, 'Cache-Control': 'no-store' }
    });
  }

  const { partial, start, end } = parsedRange;
  if (total === 0) {
    return new Response(new Uint8Array(0), {
      status: 200,
      headers: {
        'Content-Type': mimeType,
        'Content-Length': '0',
        'Accept-Ranges': 'bytes',
        'Cache-Control': 'no-store'
      }
    });
  }

  const contentLength = end - start + 1;
  const status = partial || contentLength < total ? 206 : 200;
  const respHeaders = {
    'Content-Type': mimeType,
    'Content-Length': String(contentLength),
    'Accept-Ranges': 'bytes',
    'Cache-Control': 'no-store'
  };
  if (status === 206) {
    respHeaders['Content-Range'] = `bytes ${start}-${end}/${total}`;
  }
  if (request.method === 'HEAD') {
    return new Response(null, { status, headers: respHeaders });
  }

  const chunkSize = header.chunkSize;
  const totalChunks = Math.ceil(total / chunkSize);
  const firstChunk = Math.floor(start / chunkSize);
  const lastChunk = Math.floor(end / chunkSize);
  const stride = chunkSize + C.GCM_TAG_LEN;

  const headerSize = header.headerSize || C.HEADER_SIZE;
  const cipherStart = headerSize + firstChunk * stride;
  const lastPlainLen = lastChunk === totalChunks - 1 ? total - lastChunk * chunkSize : chunkSize;
  const cipherEnd = headerSize + lastChunk * stride + lastPlainLen + C.GCM_TAG_LEN - 1;
  const cipherBuf = await C.fetchRangeBytes(blobUrl, cipherStart, cipherEnd, lanAuth);

  const out = new Uint8Array(contentLength);
  let cipherCursor = 0;
  let outCursor = 0;

  for (let idx = firstChunk; idx <= lastChunk; idx++) {
    const expectedPlain = idx === totalChunks - 1 ? total - idx * chunkSize : chunkSize;
    const encLen = expectedPlain + C.GCM_TAG_LEN;
    const slice = cipherBuf.subarray(cipherCursor, cipherCursor + encLen);
    cipherCursor += encLen;

    const iv = C.buildChunkIv(header.baseNonce, idx);
    const alg = header.usesHeaderAad
      ? { name: 'AES-GCM', iv, additionalData: header.rawHeader }
      : { name: 'AES-GCM', iv };
    const plain = new Uint8Array(await crypto.subtle.decrypt(alg, key, slice));

    const chunkStartOffset = idx * chunkSize;
    const copyFrom = Math.max(0, start - chunkStartOffset);
    const copyTo = Math.min(plain.length, end - chunkStartOffset + 1);
    if (copyTo > copyFrom) {
      out.set(plain.subarray(copyFrom, copyTo), outCursor);
      outCursor += copyTo - copyFrom;
    }
  }

  return new Response(out, { status, headers: respHeaders });
}

self.addEventListener('fetch', (event) => {
  const url = new URL(event.request.url);
  if (url.origin !== self.location.origin || !url.pathname.startsWith('/vault-stream/')) {
    return;
  }
  const itemId = decodeURIComponent(url.pathname.slice('/vault-stream/'.length));
  event.respondWith(
    handleVaultStream(itemId, event.request).catch(() => new Response('Vault decryption error', { status: 500 }))
  );
});
