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

  const MAGIC_MRB1 = new Uint8Array([0x4d, 0x52, 0x42, 0x31]); // "MRB1"
  const PORTABLE_SALT_LEN = 16;
  const PORTABLE_HEADER_SIZE = 4 + PORTABLE_SALT_LEN + 4; // 24 bytes
  const PORTABLE_PBKDF2_ITERATIONS = 600000;
  const PORTABLE_MAX_TITLE_BYTES = 1024;
  const PORTABLE_META_MIN_LEN = 32; // u16 + u16 + u64 + f32 + u64 + u64
  const PORTABLE_META_MAX_LEN = PORTABLE_META_MIN_LEN + PORTABLE_MAX_TITLE_BYTES + 0xffff;
  const PORTABLE_META_MAX_ENC_LEN = 256 * 1024;
  const PORTABLE_MAX_PLAINTEXT_SIZE = 512 * 1024 * 1024; // 512 MiB
  const PORTABLE_MAX_FILE_SIZE = PORTABLE_MAX_PLAINTEXT_SIZE + 16 * 1024 * 1024;

  function assertActive(checkActive) {
    if (typeof checkActive === 'function' && checkActive() === false) {
      throw new Error('私密空间已锁定或操作已取消');
    }
  }

  function writeUint64BE(view, offset, value) {
    if (!Number.isInteger(value) || value < 0 || !Number.isSafeInteger(value)) {
      throw new Error('无效的无符号 64 位整数');
    }
    view.setUint32(offset, Math.floor(value / 4294967296), false);
    view.setUint32(offset + 4, value >>> 0, false);
  }

  function readUint64BE(view, offset) {
    const hi = view.getUint32(offset, false);
    const lo = view.getUint32(offset + 4, false);
    const value = hi * 4294967296 + lo;
    if (!Number.isSafeInteger(value)) {
      throw new Error('无符号 64 位整数超出安全范围');
    }
    return value;
  }

  function normalizeUint64(value, fieldName) {
    if (typeof value === 'bigint') {
      if (value < 0n || value > BigInt(Number.MAX_SAFE_INTEGER)) {
        throw new Error(`无效的元数据字段: ${fieldName}`);
      }
      return Number(value);
    }
    const num = Number(value);
    if (!Number.isFinite(num) || !Number.isInteger(num) || num < 0 || !Number.isSafeInteger(num)) {
      throw new Error(`无效的元数据字段: ${fieldName}`);
    }
    return num;
  }

  async function derivePortableKey(password, saltBytes, usages) {
    if (typeof password !== 'string' || password.length === 0) {
      throw new Error('备份密码不能为空');
    }
    if (!(saltBytes instanceof Uint8Array) || saltBytes.length !== PORTABLE_SALT_LEN) {
      throw new Error('无效的备份盐值长度');
    }
    const enc = new TextEncoder();
    const baseKey = await crypto.subtle.importKey(
      'raw',
      enc.encode(password),
      'PBKDF2',
      false,
      ['deriveKey']
    );
    return crypto.subtle.deriveKey(
      {
        name: 'PBKDF2',
        salt: saltBytes,
        iterations: PORTABLE_PBKDF2_ITERATIONS,
        hash: 'SHA-256'
      },
      baseKey,
      { name: 'AES-GCM', length: 256 },
      false,
      usages
    );
  }

  function buildAndroidMrv1Header(chunkSize, plaintextLength, baseNonce12) {
    if (!Number.isInteger(chunkSize) || chunkSize <= 0 || chunkSize > 1024 * 1024) {
      throw new Error('无效的 Android MRV1 分块大小');
    }
    if (!(baseNonce12 instanceof Uint8Array) || baseNonce12.length !== 12) {
      throw new Error('无效的 Android MRV1 随机数长度');
    }
    const header = new Uint8Array(ANDROID_HEADER_SIZE);
    header.set(MAGIC_V1, 0);
    const view = new DataView(header.buffer);
    view.setUint32(4, chunkSize >>> 0, false);
    writeUint64BE(view, 8, plaintextLength);
    header.set(baseNonce12, 16);
    view.setUint32(28, 1, false);
    return header;
  }

  function buildMrv2Header(chunkSize, plaintextLength, baseNonce8) {
    if (!Number.isInteger(chunkSize) || chunkSize <= 0 || chunkSize > 1024 * 1024) {
      throw new Error('无效的 MRV2 分块大小');
    }
    if (!(baseNonce8 instanceof Uint8Array) || baseNonce8.length !== 8) {
      throw new Error('无效的 MRV2 随机数长度');
    }
    const header = new Uint8Array(HEADER_SIZE);
    header.set(MAGIC_V2, 0);
    const view = new DataView(header.buffer);
    view.setUint32(4, chunkSize >>> 0, false);
    writeUint64BE(view, 8, plaintextLength);
    header.set(baseNonce8, 16);
    return header;
  }

  function calcAndroidMrv1EncryptedSize(plaintextLength, chunkSize) {
    if (plaintextLength === 0) return ANDROID_HEADER_SIZE;
    const totalChunks = Math.ceil(plaintextLength / chunkSize);
    const total = ANDROID_HEADER_SIZE + plaintextLength + totalChunks * GCM_TAG_LEN;
    if (!Number.isSafeInteger(total)) {
      throw new Error('加密分段长度溢出');
    }
    return total;
  }

  function encodePortableMetadata(meta, originalSize) {
    if (!meta || typeof meta !== 'object') {
      throw new Error('无效的备份元数据');
    }
    const enc = new TextEncoder();
    const titleBytes = enc.encode(meta.title == null ? '' : String(meta.title));
    if (!meta.title?.trim() || /[\x00-\x1f\x7f]/.test(meta.title) || titleBytes.length > PORTABLE_MAX_TITLE_BYTES) {
      throw new Error('备份标题超过 1024 字节限制');
    }
    const mediaTypeBytes = enc.encode(meta.mediaType == null ? '' : String(meta.mediaType));
    if (!['PDF','WORD','PPT','TEXT','EPUB','VIDEO','IMAGE','AUDIO','COMIC'].includes(meta.mediaType)) {
      throw new Error('媒体类型长度超出限制');
    }
    const safeOriginalSize = normalizeUint64(originalSize, 'originalSize');
    if (safeOriginalSize > PORTABLE_MAX_PLAINTEXT_SIZE) {
      throw new Error('文件超过 512 MiB 便携备份上限');
    }
    const rawProgress = meta.progress == null ? 0 : Number(meta.progress);
    if (!Number.isFinite(rawProgress)) {
      throw new Error('无效的阅读进度');
    }
    const progress = Math.min(1, Math.max(0, rawProgress === 0 ? 0 : rawProgress));
    const lastPosition = normalizeUint64(meta.lastPosition ?? 0, 'lastPosition');
    const totalUnits = normalizeUint64(meta.totalUnits ?? 0, 'totalUnits');

    const totalLen = PORTABLE_META_MIN_LEN + titleBytes.length + mediaTypeBytes.length;
    const out = new Uint8Array(totalLen);
    const view = new DataView(out.buffer);
    let pos = 0;

    view.setUint16(pos, titleBytes.length, false);
    pos += 2;
    out.set(titleBytes, pos);
    pos += titleBytes.length;

    view.setUint16(pos, mediaTypeBytes.length, false);
    pos += 2;
    out.set(mediaTypeBytes, pos);
    pos += mediaTypeBytes.length;

    writeUint64BE(view, pos, safeOriginalSize);
    pos += 8;
    view.setFloat32(pos, progress, false);
    pos += 4;
    writeUint64BE(view, pos, lastPosition);
    pos += 8;
    writeUint64BE(view, pos, totalUnits);

    return out;
  }

  function decodePortableMetadata(bytes) {
    if (!(bytes instanceof Uint8Array) || bytes.length < PORTABLE_META_MIN_LEN || bytes.length > PORTABLE_META_MAX_LEN) {
      throw new Error('备份元数据长度无效');
    }
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const dec = new TextDecoder('utf-8', { fatal: true });
    let pos = 0;

    const titleLen = view.getUint16(pos, false);
    pos += 2;
    if (titleLen > PORTABLE_MAX_TITLE_BYTES || pos + titleLen + 2 > bytes.length) {
      throw new Error('备份元数据标题长度无效');
    }
    let title;
    try {
      title = dec.decode(bytes.subarray(pos, pos + titleLen));
    } catch {
      throw new Error('备份元数据标题 UTF-8 编码无效');
    }
    pos += titleLen;

    const mediaTypeLen = view.getUint16(pos, false);
    pos += 2;
    if (pos + mediaTypeLen + 28 !== bytes.length) {
      throw new Error('备份元数据存在截断或多余尾部数据');
    }
    let mediaType;
    try {
      mediaType = dec.decode(bytes.subarray(pos, pos + mediaTypeLen));
    } catch {
      throw new Error('备份元数据媒体类型 UTF-8 编码无效');
    }
    pos += mediaTypeLen;

    const originalSize = readUint64BE(view, pos);
    pos += 8;
    if (originalSize > PORTABLE_MAX_PLAINTEXT_SIZE) {
      throw new Error('备份元数据原文件大小超过 512 MiB 上限');
    }
    const progress = view.getFloat32(pos, false);
    pos += 4;
    if (!Number.isFinite(progress) || progress < 0 || progress > 1) {
      throw new Error('备份元数据阅读进度无效');
    }
    const lastPosition = readUint64BE(view, pos);
    pos += 8;
    const totalUnits = readUint64BE(view, pos);

    return { title, mediaType, originalSize, progress, lastPosition, totalUnits };
  }

  async function encryptAndroidMrv1Bytes(plainBytes, key, chunkSize, checkActive) {
    assertActive(checkActive);
    const baseNonce = randomBytes(12);
    const header = buildAndroidMrv1Header(chunkSize, plainBytes.byteLength, baseNonce);
    const parts = [header];
    let totalLen = header.byteLength;

    if (plainBytes.byteLength > 0) {
      const totalChunks = Math.ceil(plainBytes.byteLength / chunkSize);
      for (let i = 0; i < totalChunks; i++) {
        assertActive(checkActive);
        const start = i * chunkSize;
        const end = Math.min(start + chunkSize, plainBytes.byteLength);
        const iv = buildChunkIv(baseNonce, i);
        const encBuf = await crypto.subtle.encrypt(
          { name: 'AES-GCM', iv, additionalData: header },
          key,
          plainBytes.subarray(start, end)
        );
        const encBytes = new Uint8Array(encBuf);
        parts.push(encBytes);
        totalLen += encBytes.byteLength;
      }
    }

    return { parts, totalLen, baseNonce };
  }

  async function exportPortable(url, key, password, meta, checkActive) {
    assertActive(checkActive);
    if (!key) throw new Error('缺少本机加密密钥');
    if (typeof password !== 'string' || password.length === 0) {
      throw new Error('备份密码不能为空');
    }

    const srcHdr = await fetchHeader(url);
    assertActive(checkActive);
    if (!srcHdr.plaintextLength || srcHdr.plaintextLength > PORTABLE_MAX_PLAINTEXT_SIZE) {
      throw new Error('文件超过 512 MiB 便携备份上限');
    }

    const metaPlain = encodePortableMetadata(meta, srcHdr.plaintextLength);
    let encMeta;
    let portableKey;
    const salt = randomBytes(PORTABLE_SALT_LEN);

    try {
      portableKey = await derivePortableKey(password, salt, ['encrypt']);
      assertActive(checkActive);
      encMeta = await encryptAndroidMrv1Bytes(metaPlain, portableKey, DEFAULT_CHUNK_SIZE, checkActive);
    } finally {
      metaPlain.fill(0);
    }

    if (encMeta.totalLen > 0xffffffff) {
      throw new Error('加密元数据长度超出限制');
    }

    const prefixHeader = new Uint8Array(PORTABLE_HEADER_SIZE);
    prefixHeader.set(MAGIC_MRB1, 0);
    prefixHeader.set(salt, 4);
    new DataView(prefixHeader.buffer).setUint32(20, encMeta.totalLen >>> 0, false);

    let contentNonce = randomBytes(12);
    while (contentNonce.every((b, i) => b === encMeta.baseNonce[i])) {
      contentNonce = randomBytes(12);
    }

    const contentChunkSize = srcHdr.chunkSize;
    const contentHeader = buildAndroidMrv1Header(contentChunkSize, srcHdr.plaintextLength, contentNonce);
    const parts = [prefixHeader, ...encMeta.parts, contentHeader];

    let writtenBytes = 0;
    let contentChunkIndex = 0;
    const expectedChunks = srcHdr.plaintextLength === 0
      ? 0
      : Math.ceil(srcHdr.plaintextLength / contentChunkSize);

    const streamHdr = await decryptChunkedToCallback(url, key, async (plain, offset, totalLength) => {
      try {
        assertActive(checkActive);
        if (totalLength !== srcHdr.plaintextLength) {
          throw new Error('源加密文件长度发生变化');
        }
        if (srcHdr.plaintextLength === 0) {
          if (plain.byteLength !== 0 || offset !== 0) {
            throw new Error('空文件解密分块异常');
          }
          return;
        }
        if (offset !== writtenBytes) {
          throw new Error('加密流分块偏移异常');
        }
        const expectedPlain = contentChunkIndex === expectedChunks - 1
          ? srcHdr.plaintextLength - contentChunkIndex * contentChunkSize
          : contentChunkSize;
        if (plain.byteLength !== expectedPlain) {
          throw new Error('加密流分块长度异常');
        }
        const iv = buildChunkIv(contentNonce, contentChunkIndex);
        const encBuf = await crypto.subtle.encrypt(
          { name: 'AES-GCM', iv, additionalData: contentHeader },
          portableKey,
          plain
        );
        parts.push(new Uint8Array(encBuf));
        writtenBytes += plain.byteLength;
        contentChunkIndex++;
      } finally {
        plain.fill(0);
      }
    });

    assertActive(checkActive);
    if (
      streamHdr.plaintextLength !== srcHdr.plaintextLength ||
      streamHdr.chunkSize !== srcHdr.chunkSize ||
      writtenBytes !== srcHdr.plaintextLength ||
      contentChunkIndex !== expectedChunks
    ) {
      throw new Error('源加密文件不完整');
    }

    return new Blob(parts, { type: 'application/octet-stream' });
  }

  async function restorePortable(file, key, password, checkActive) {
    assertActive(checkActive);
    if (!key) throw new Error('缺少本机加密密钥');
    if (typeof password !== 'string' || password.length === 0) {
      throw new Error('备份密码不能为空');
    }

    const source = (typeof Blob !== 'undefined' && file instanceof Blob)
      ? file
      : (file instanceof ArrayBuffer || ArrayBuffer.isView(file))
        ? new Blob([file])
        : file;
    if (!source || typeof source.size !== 'number' || typeof source.slice !== 'function') {
      throw new Error('无效的备份文件');
    }

    const fileSize = source.size;
    if (fileSize === 0) {
      throw new Error('备份文件为空');
    }
    if (fileSize < PORTABLE_HEADER_SIZE) {
      throw new Error('备份文件头部被截断');
    }
    if (fileSize > PORTABLE_MAX_FILE_SIZE) {
      throw new Error('备份文件超过 512 MiB 上限');
    }

    const prefix = new Uint8Array(await source.slice(0, PORTABLE_HEADER_SIZE).arrayBuffer());
    if (prefix.length !== PORTABLE_HEADER_SIZE) {
      throw new Error('备份文件头部读取不完整');
    }
    if (!MAGIC_MRB1.every((b, i) => prefix[i] === b)) {
      throw new Error('文件不是有效的 MRB1 便携备份格式');
    }

    const salt = prefix.slice(4, 20);
    const encryptedMetaLen = new DataView(prefix.buffer, prefix.byteOffset, prefix.byteLength).getUint32(20, false);
    if (encryptedMetaLen < ANDROID_HEADER_SIZE + PORTABLE_META_MIN_LEN + GCM_TAG_LEN) {
      throw new Error('备份元数据段长度无效');
    }
    if (encryptedMetaLen > PORTABLE_META_MAX_ENC_LEN) {
      throw new Error('备份元数据段超出长度限制');
    }
    const contentOffset = PORTABLE_HEADER_SIZE + encryptedMetaLen;
    if (contentOffset > fileSize) {
      throw new Error('备份文件元数据段被截断');
    }
    if (contentOffset + ANDROID_HEADER_SIZE > fileSize) {
      throw new Error('备份文件内容段头部被截断');
    }

    const metaHdrBytes = new Uint8Array(
      await source.slice(PORTABLE_HEADER_SIZE, PORTABLE_HEADER_SIZE + ANDROID_HEADER_SIZE).arrayBuffer()
    );
    const metaHdr = parseHeader(metaHdrBytes, true);
    if (!metaHdr.usesHeaderAad) {
      throw new Error('备份元数据段缺少 MRV1 头部认证标志');
    }
    if (metaHdr.plaintextLength < PORTABLE_META_MIN_LEN || metaHdr.plaintextLength > PORTABLE_META_MAX_LEN) {
      throw new Error('备份元数据明文长度无效');
    }
    const expectedMetaEncLen = calcAndroidMrv1EncryptedSize(metaHdr.plaintextLength, metaHdr.chunkSize);
    if (expectedMetaEncLen !== encryptedMetaLen) {
      throw new Error('备份元数据段存在截断或多余数据');
    }

    const contentHdrBytes = new Uint8Array(
      await source.slice(contentOffset, contentOffset + ANDROID_HEADER_SIZE).arrayBuffer()
    );
    const contentHdr = parseHeader(contentHdrBytes, true);
    if (!contentHdr.usesHeaderAad) {
      throw new Error('备份内容段缺少 MRV1 头部认证标志');
    }
    if (!contentHdr.plaintextLength || contentHdr.chunkSize < 4096 || contentHdr.plaintextLength > PORTABLE_MAX_PLAINTEXT_SIZE) {
      throw new Error('备份文件内容超过 512 MiB 上限');
    }
    if (metaHdr.baseNonce.every((b, i) => b === contentHdr.baseNonce[i])) {
      throw new Error('备份分段随机数重复');
    }
    const expectedContentEncLen = calcAndroidMrv1EncryptedSize(contentHdr.plaintextLength, contentHdr.chunkSize);
    const actualContentEncLen = fileSize - contentOffset;
    if (actualContentEncLen < expectedContentEncLen) {
      throw new Error('备份文件内容被截断');
    }
    if (actualContentEncLen > expectedContentEncLen) {
      throw new Error('备份文件包含多余尾部垃圾数据');
    }

    assertActive(checkActive);
    const portableKey = await derivePortableKey(password, salt, ['decrypt']);
    assertActive(checkActive);

    const metaPlain = new Uint8Array(metaHdr.plaintextLength);
    let meta;
    try {
      const metaChunks = Math.ceil(metaHdr.plaintextLength / metaHdr.chunkSize);
      let metaReadPos = PORTABLE_HEADER_SIZE + ANDROID_HEADER_SIZE;
      let metaWritePos = 0;

      for (let i = 0; i < metaChunks; i++) {
        assertActive(checkActive);
        const expectedPlain = i === metaChunks - 1
          ? metaHdr.plaintextLength - i * metaHdr.chunkSize
          : metaHdr.chunkSize;
        const encLen = expectedPlain + GCM_TAG_LEN;
        const encSlice = await source.slice(metaReadPos, metaReadPos + encLen).arrayBuffer();
        if (encSlice.byteLength !== encLen) {
          throw new Error('备份元数据段被截断');
        }
        metaReadPos += encLen;
        const iv = buildChunkIv(metaHdr.baseNonce, i);
        let plainBuf;
        try {
          plainBuf = await crypto.subtle.decrypt(
            { name: 'AES-GCM', iv, additionalData: metaHdr.rawHeader },
            portableKey,
            encSlice
          );
        } catch {
          throw new Error('备份密码错误或元数据已损坏');
        }
        if (plainBuf.byteLength !== expectedPlain) {
          new Uint8Array(plainBuf).fill(0);
          throw new Error('备份元数据分块长度异常');
        }
        metaPlain.set(new Uint8Array(plainBuf), metaWritePos);
        new Uint8Array(plainBuf).fill(0);
        metaWritePos += expectedPlain;
      }

      if (metaReadPos !== contentOffset || metaWritePos !== metaHdr.plaintextLength) {
        throw new Error('备份元数据段不完整');
      }
      meta = decodePortableMetadata(metaPlain);
    } finally {
      metaPlain.fill(0);
    }

    if (meta.originalSize !== contentHdr.plaintextLength) {
      throw new Error('备份元数据原文件大小与内容长度不一致');
    }

    const mrv2Nonce = randomBytes(8);
    const mrv2Header = buildMrv2Header(contentHdr.chunkSize, contentHdr.plaintextLength, mrv2Nonce);
    const outParts = [mrv2Header];

    {
      const totalChunks = Math.ceil(contentHdr.plaintextLength / contentHdr.chunkSize);
      let readPos = contentOffset + ANDROID_HEADER_SIZE;

      for (let i = 0; i < totalChunks; i++) {
        assertActive(checkActive);
        const expectedPlain = i === totalChunks - 1
          ? contentHdr.plaintextLength - i * contentHdr.chunkSize
          : contentHdr.chunkSize;
        const encLen = expectedPlain + GCM_TAG_LEN;
        const encSlice = await source.slice(readPos, readPos + encLen).arrayBuffer();
        if (encSlice.byteLength !== encLen) {
          throw new Error('备份文件内容被截断');
        }
        readPos += encLen;

        const srcIv = buildChunkIv(contentHdr.baseNonce, i);
        let plainBuf;
        try {
          plainBuf = await crypto.subtle.decrypt(
            { name: 'AES-GCM', iv: srcIv, additionalData: contentHdr.rawHeader },
            portableKey,
            encSlice
          );
        } catch {
          throw new Error('备份密码错误或文件内容已损坏');
        }

        try {
          if (plainBuf.byteLength !== expectedPlain) {
            throw new Error('备份内容分块长度异常');
          }
          assertActive(checkActive);
          const dstIv = buildChunkIv(mrv2Nonce, i);
          const dstEncBuf = await crypto.subtle.encrypt(
            { name: 'AES-GCM', iv: dstIv, additionalData: mrv2Header },
            key,
            plainBuf
          );
          outParts.push(new Uint8Array(dstEncBuf));
        } finally {
          new Uint8Array(plainBuf).fill(0);
        }
      }

      if (readPos !== fileSize) {
        throw new Error('备份文件存在未读取的尾部数据');
      }
    }

    assertActive(checkActive);
    return {
      blob: new Blob(outParts, { type: 'application/octet-stream' }),
      meta
    };
  }

  return {
    exportPortable,
    restorePortable,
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
