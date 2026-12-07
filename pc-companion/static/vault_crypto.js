/**
 * MyReader Zero-Knowledge Chunked AES-256-GCM Engine (WebCrypto)
 * Supports:
 * - Legacy `MRV1` (24-byte header, no GCM AAD) for seamless backward compatibility
 * - `MRV2` (24-byte header, header authenticated as GCM AAD) for all new encryptions
 *
 * Header (24 bytes):
 *   [0..3]   ASCII "MRV1" or "MRV2"
 *   [4..7]   int32 BE chunkSize (default 65536)
 *   [8..15]  int64 BE plaintextLength
 *   [16..23] 8-byte random baseNonce
 * Chunk i:
 *   12-byte IV = baseNonce (8B) || int32 BE chunkIndex (4B)
 *   AES-256-GCM ciphertext + 16-byte auth tag (with 24-byte header as AAD for MRV2)
 */
(typeof window !== 'undefined' ? window : globalThis).MyReaderVaultCrypto = (() => {
  const MAGIC_V1 = new Uint8Array([0x4d, 0x52, 0x56, 0x31]); // "MRV1"
  const MAGIC_V2 = new Uint8Array([0x4d, 0x52, 0x56, 0x32]); // "MRV2"
  const HEADER_SIZE = 24;
  const ANDROID_HEADER_SIZE = 32;
  const GCM_TAG_LEN = 16;
  const DEFAULT_CHUNK_SIZE = 64 * 1024;
  const PBKDF2_ITERATIONS = 120000;

  function toBase64(bytes) {
    let bin = '';
    const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
    for (let i = 0; i < arr.length; i++) bin += String.fromCharCode(arr[i]);
    return btoa(bin);
  }

  function fromBase64(b64) {
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function randomBytes(len) {
    const out = new Uint8Array(len);
    crypto.getRandomValues(out);
    return out;
  }

  async function deriveKey(passphrase, saltBytes) {
    const enc = new TextEncoder();
    const baseKey = await crypto.subtle.importKey(
      'raw',
      enc.encode(passphrase),
      'PBKDF2',
      false,
      ['deriveKey']
    );
    return crypto.subtle.deriveKey(
      {
        name: 'PBKDF2',
        salt: saltBytes,
        iterations: PBKDF2_ITERATIONS,
        hash: 'SHA-256'
      },
      baseKey,
      { name: 'AES-GCM', length: 256 },
      false,
      ['encrypt', 'decrypt']
    );
  }

  async function deriveLanKeys(passphrase) {
    const encoder = new TextEncoder();
    const material = await crypto.subtle.importKey('raw', encoder.encode(passphrase.trim()), 'PBKDF2', false, ['deriveBits']);
    const params = { name: 'PBKDF2', salt: encoder.encode('MyReader.LanVault.Session.v2'),
      iterations: 65536, hash: 'SHA-256' };
    const bits = await crypto.subtle.deriveBits(params, material, 256);
    try {
      return {
        key: await crypto.subtle.importKey('raw', bits, 'AES-GCM', false, ['decrypt']),
        authKey: await crypto.subtle.importKey('raw', bits, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign'])
      };
    } finally {
      new Uint8Array(bits).fill(0);
    }
  }

  async function lanAuthHeaders(authKey, path, method = 'GET') {
    const timestamp = String(Math.floor(Date.now() / 1000));
    const message = new TextEncoder().encode(`MYREADER_LAN_VAULT_V2:${method}:${path}:${timestamp}`);
    const tag = await crypto.subtle.sign('HMAC', authKey, message);
    return { 'X-Vault-Timestamp': timestamp, 'X-Vault-Auth': toBase64(new Uint8Array(tag)) };
  }

  async function computeVerifier(key, saltBytes) {
    const iv = new Uint8Array(12);
    iv.set(saltBytes.slice(0, 12));
    const msg = new TextEncoder().encode('MYREADER_VAULT_VERIFY_V1');
    const ct = await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, msg);
    return toBase64(new Uint8Array(ct));
  }

  async function verifyPassphrase(passphrase, saltB64, expectedVerifierB64) {
    try {
      const salt = fromBase64(saltB64);
      const key = await deriveKey(passphrase, salt);
      const actual = await computeVerifier(key, salt);
      return actual === expectedVerifierB64 ? key : null;
    } catch {
      return null;
    }
  }

  function buildChunkIv(baseNonce8, chunkIndex) {
    if (baseNonce8.length === 12) {
      const nonce = baseNonce8.slice();
      let index = BigInt(chunkIndex);
      for (let i = 11; i >= 4; i--) {
        nonce[i] ^= Number(index & 255n);
        index >>= 8n;
      }
      return nonce;
    }
    const iv = new Uint8Array(12);
    iv.set(baseNonce8, 0);
    const view = new DataView(iv.buffer);
    view.setUint32(8, chunkIndex >>> 0, false);
    return iv;
  }

  function parseHeader(headerBytes, androidMrv1 = false) {
    const headerSize = androidMrv1 ? ANDROID_HEADER_SIZE : HEADER_SIZE;
    if (headerBytes.byteLength < headerSize) {
      throw new Error('无效的 MRV 加密头部');
    }
    const rawHeader = new Uint8Array(headerBytes).slice(0, headerSize);
    const isV1 = MAGIC_V1.every((b, i) => rawHeader[i] === b);
    const isV2 = MAGIC_V2.every((b, i) => rawHeader[i] === b);
    if ((!isV1 && !isV2) || (androidMrv1 && !isV1)) {
      throw new Error('文件不是有效的 MRV 加密格式');
    }
    const view = new DataView(rawHeader.buffer, rawHeader.byteOffset, rawHeader.byteLength);
    const chunkSize = view.getUint32(4, false);
    if (!chunkSize || chunkSize > 1024 * 1024) throw new Error('无效的加密分块大小');
    const hi = view.getUint32(8, false);
    const lo = view.getUint32(12, false);
    const plaintextLength = hi * 4294967296 + lo;
    if (!Number.isSafeInteger(plaintextLength)) throw new Error('无效的加密文件大小');
    const baseNonce = rawHeader.slice(16, androidMrv1 ? 28 : 24);
    const flags = androidMrv1 ? view.getUint32(28, false) : 0;
    if (androidMrv1 && flags > 1) throw new Error('不支持的 MRV1 加密头部');
    return {
      version: isV2 ? 2 : 1,
      usesHeaderAad: isV2 || flags === 1,
      headerSize,
      androidMrv1,
      chunkSize,
      plaintextLength,
      baseNonce,
      rawHeader
    };
  }

  async function encryptMetadata(obj, key) {
    const iv = randomBytes(12);
    const plain = new TextEncoder().encode(JSON.stringify(obj));
    const ct = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, plain));
    const packed = new Uint8Array(12 + ct.length);
    packed.set(iv, 0);
    packed.set(ct, 12);
    return toBase64(packed);
  }

  async function decryptMetadata(b64, key) {
    const packed = fromBase64(b64);
    if (packed.length < 28) throw new Error('无效的加密元数据');
    const iv = packed.subarray(0, 12);
    const ct = packed.subarray(12);
    const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv }, key, ct);
    return JSON.parse(new TextDecoder().decode(plain));
  }

  /**
   * Encrypts an ArrayBuffer or File/Blob into an MRV2 chunked Blob (header-authenticated) in 64KB chunks.
   */
  async function encryptBlob(fileOrBlob, key, onProgress) {
    const total = fileOrBlob.size;
    const baseNonce = randomBytes(8);
    const header = new Uint8Array(HEADER_SIZE);
    header.set(MAGIC_V2, 0);
    const hView = new DataView(header.buffer);
    hView.setUint32(4, DEFAULT_CHUNK_SIZE, false);
    hView.setUint32(8, Math.floor(total / 4294967296), false);
    hView.setUint32(12, total >>> 0, false);
    header.set(baseNonce, 16);

    const parts = [header];
    let offset = 0;
    let chunkIndex = 0;

    while (offset < total || (total === 0 && chunkIndex === 0)) {
      const end = Math.min(offset + DEFAULT_CHUNK_SIZE, total);
      const plainBuf = await fileOrBlob.slice(offset, end).arrayBuffer();
      const iv = buildChunkIv(baseNonce, chunkIndex);
      const encBuf = await crypto.subtle.encrypt(
        { name: 'AES-GCM', iv, additionalData: header },
        key,
        plainBuf
      );
      parts.push(new Uint8Array(encBuf));
      offset = end;
      chunkIndex++;
      if (onProgress) onProgress(total > 0 ? offset / total : 1);
      if (total === 0) break;
    }

    return new Blob(parts, { type: 'application/octet-stream' });
  }

  /**
   * Decrypts an MRV1 or MRV2 ArrayBuffer back to a Blob with target MIME type.
   */
  async function decryptArrayBuffer(buffer, key, mimeType = 'application/octet-stream', onProgress) {
    const u8 = new Uint8Array(buffer);
    const hdr = parseHeader(u8.subarray(0, HEADER_SIZE));
    const { chunkSize, plaintextLength, baseNonce, usesHeaderAad, rawHeader } = hdr;
    const encChunkFull = chunkSize + GCM_TAG_LEN;
    const totalChunks = plaintextLength === 0 ? 1 : Math.ceil(plaintextLength / chunkSize);

    const outParts = [];
    let readPos = HEADER_SIZE;

    for (let i = 0; i < totalChunks; i++) {
      const expectedPlain = i === totalChunks - 1
        ? plaintextLength - i * chunkSize
        : chunkSize;
      const encLen = expectedPlain + GCM_TAG_LEN;
      const slice = u8.subarray(readPos, readPos + encLen);
      const iv = buildChunkIv(baseNonce, i);
      const alg = usesHeaderAad ? { name: 'AES-GCM', iv, additionalData: rawHeader } : { name: 'AES-GCM', iv };
      const plain = await crypto.subtle.decrypt(alg, key, slice);
      outParts.push(new Uint8Array(plain));
      readPos += encLen;
      if (onProgress && (i % 16 === 0 || i === totalChunks - 1)) {
        onProgress((i + 1) / totalChunks);
      }
      if (encLen > encChunkFull) break;
    }

    return new Blob(outParts, { type: mimeType });
  }

  async function fetchRangeBytes(url, start, endInclusive, lanAuth) {
    const auth = lanAuth ? await lanAuthHeaders(lanAuth.authKey, lanAuth.path) : {};
    const res = await fetch(url, { headers: { ...auth, Range: `bytes=${start}-${endInclusive}` } });
    const range = res.headers.get('Content-Range')?.match(/^bytes (\d+)-(\d+)\/\d+$/);
    if (res.status !== 206 || !range || Number(range[1]) !== start || Number(range[2]) !== endInclusive) {
      throw new Error(`无效的加密文件范围响应 (HTTP ${res.status})`);
    }
    const bytes = new Uint8Array(await res.arrayBuffer());
    if (bytes.length !== endInclusive - start + 1) throw new Error('加密文件范围不完整');
    return bytes;
  }

  async function fetchHeader(url, lanAuth) {
    const bytes = await fetchRangeBytes(url, 0, (lanAuth ? ANDROID_HEADER_SIZE : HEADER_SIZE) - 1, lanAuth);
    return parseHeader(bytes, Boolean(lanAuth));
  }

  /**
   * Streams and decrypts an encrypted blob in bounded ~512KB Range batches without buffering the entire ciphertext in RAM.
   */
  async function decryptChunkedToCallback(url, key, onChunk, onProgress, lanAuth) {
    const hdr = await fetchHeader(url, lanAuth);
    const { chunkSize, plaintextLength, baseNonce, usesHeaderAad, rawHeader, headerSize } = hdr;
    if (plaintextLength === 0) {
      if (hdr.androidMrv1) return hdr;
      const zeroIv = buildChunkIv(baseNonce, 0);
      const zeroEnd = HEADER_SIZE + GCM_TAG_LEN - 1;
      const zeroEnc = await fetchRangeBytes(url, HEADER_SIZE, zeroEnd);
      const alg = usesHeaderAad ? { name: 'AES-GCM', iv: zeroIv, additionalData: rawHeader } : { name: 'AES-GCM', iv: zeroIv };
      const plain = new Uint8Array(await crypto.subtle.decrypt(alg, key, zeroEnc));
      await onChunk(plain, 0, 0);
      if (onProgress) onProgress(1);
      return hdr;
    }

    const totalChunks = Math.ceil(plaintextLength / chunkSize);
    const stride = chunkSize + GCM_TAG_LEN;
    const batchSize = 8;

    for (let batchStart = 0; batchStart < totalChunks; batchStart += batchSize) {
      const batchEnd = Math.min(totalChunks - 1, batchStart + batchSize - 1);
      const rangeStart = headerSize + batchStart * stride;
      const lastPlainLen = batchEnd === totalChunks - 1 ? plaintextLength - batchEnd * chunkSize : chunkSize;
      const rangeEnd = headerSize + batchEnd * stride + lastPlainLen + GCM_TAG_LEN - 1;
      const buf = await fetchRangeBytes(url, rangeStart, rangeEnd, lanAuth);

      let cursor = 0;
      for (let idx = batchStart; idx <= batchEnd; idx++) {
        const expectedPlain = idx === totalChunks - 1 ? plaintextLength - idx * chunkSize : chunkSize;
        const encLen = expectedPlain + GCM_TAG_LEN;
        const slice = buf.subarray(cursor, cursor + encLen);
        cursor += encLen;
        const iv = buildChunkIv(baseNonce, idx);
        const alg = usesHeaderAad ? { name: 'AES-GCM', iv, additionalData: rawHeader } : { name: 'AES-GCM', iv };
        const plain = new Uint8Array(await crypto.subtle.decrypt(alg, key, slice));
        await onChunk(plain, idx * chunkSize, plaintextLength);
      }
      if (onProgress) onProgress((batchEnd + 1) / totalChunks);
    }
    return hdr;
  }

  /**
   * Generates a compact encrypted JPEG thumbnail Blob for images/videos in the Vault.
   */
  async function makeEncryptedThumbnail(file, mediaType, key) {
    try {
      const canvas = document.createElement('canvas');
      canvas.width = 240;
      canvas.height = 160;
      const ctx = canvas.getContext('2d');

      if (mediaType === 'IMAGE') {
        const bmp = await createImageBitmap(file);
        const scale = Math.max(240 / bmp.width, 160 / bmp.height);
        const dw = bmp.width * scale;
        const dh = bmp.height * scale;
        ctx.drawImage(bmp, (240 - dw) / 2, (160 - dh) / 2, dw, dh);
        bmp.close();
      } else if (mediaType === 'VIDEO') {
        const url = URL.createObjectURL(file);
        await new Promise((resolve, reject) => {
          const v = document.createElement('video');
          v.muted = true;
          v.preload = 'metadata';
          v.src = url;
          v.onloadeddata = () => {
            v.currentTime = Math.min(1.0, (v.duration || 1) * 0.15);
          };
          v.onseeked = () => {
            const scale = Math.max(240 / (v.videoWidth || 240), 160 / (v.videoHeight || 160));
            const dw = (v.videoWidth || 240) * scale;
            const dh = (v.videoHeight || 160) * scale;
            ctx.drawImage(v, (240 - dw) / 2, (160 - dh) / 2, dw, dh);
            URL.revokeObjectURL(url);
            resolve();
          };
          v.onerror = () => { URL.revokeObjectURL(url); reject(new Error('video thumb failed')); };
          setTimeout(() => { URL.revokeObjectURL(url); reject(new Error('timeout')); }, 4000);
        });
      } else {
        return null;
      }

      const jpegBlob = await new Promise(res => canvas.toBlob(res, 'image/jpeg', 0.72));
      if (!jpegBlob) return null;
      return await encryptBlob(jpegBlob, key);
    } catch {
      return null;
    }
  }

  return {
    HEADER_SIZE,
    GCM_TAG_LEN,
    DEFAULT_CHUNK_SIZE,
    toBase64,
    fromBase64,
    randomBytes,
    deriveKey,
    deriveLanKeys,
    lanAuthHeaders,
    computeVerifier,
    verifyPassphrase,
    parseHeader,
    buildChunkIv,
    encryptMetadata,
    decryptMetadata,
    encryptBlob,
    decryptArrayBuffer,
    fetchHeader,
    fetchRangeBytes,
    decryptChunkedToCallback,
    makeEncryptedThumbnail
  };
})();
