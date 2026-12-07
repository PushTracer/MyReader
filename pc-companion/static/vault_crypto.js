/**
 * MyReader Zero-Knowledge Chunked AES-256-GCM Engine (WebCrypto)
 * 100% binary compatible with Android's `ChunkedAesCrypto.kt` (`MRV1` format):
 *   Header (24 bytes):
 *     [0..3]   ASCII "MRV1"
 *     [4..7]   int32 BE chunkSize (default 65536)
 *     [8..15]  int64 BE plaintextLength
 *     [16..23] 8-byte random baseNonce
 *   Chunk i:
 *     12-byte IV = baseNonce (8B) || int32 BE chunkIndex (4B)
 *     AES-256-GCM ciphertext + 16-byte auth tag
 */
window.MyReaderVaultCrypto = (() => {
  const MAGIC = new Uint8Array([0x4d, 0x52, 0x56, 0x31]); // "MRV1"
  const HEADER_SIZE = 24;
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
    const iv = new Uint8Array(12);
    iv.set(baseNonce8, 0);
    const view = new DataView(iv.buffer);
    view.setUint32(8, chunkIndex >>> 0, false);
    return iv;
  }

  function parseHeader(headerBytes) {
    if (headerBytes.byteLength < HEADER_SIZE) {
      throw new Error('无效的 MRV1 加密头部');
    }
    const u8 = new Uint8Array(headerBytes);
    for (let i = 0; i < 4; i++) {
      if (u8[i] !== MAGIC[i]) throw new Error('文件不是有效的 MRV1 加密格式');
    }
    const view = new DataView(u8.buffer, u8.byteOffset, u8.byteLength);
    const chunkSize = view.getUint32(4, false);
    const hi = view.getUint32(8, false);
    const lo = view.getUint32(12, false);
    const plaintextLength = hi * 4294967296 + lo;
    const baseNonce = u8.slice(16, 24);
    return { chunkSize, plaintextLength, baseNonce };
  }

  /**
   * Encrypts an ArrayBuffer or File/Blob into an MRV1 chunked Blob in 64KB chunks.
   */
  async function encryptBlob(fileOrBlob, key, onProgress) {
    const total = fileOrBlob.size;
    const baseNonce = randomBytes(8);
    const header = new Uint8Array(HEADER_SIZE);
    header.set(MAGIC, 0);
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
      const encBuf = await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, plainBuf);
      parts.push(new Uint8Array(encBuf));
      offset = end;
      chunkIndex++;
      if (onProgress) onProgress(total > 0 ? offset / total : 1);
      if (total === 0) break;
    }

    return new Blob(parts, { type: 'application/octet-stream' });
  }

  /**
   * Decrypts an MRV1 ArrayBuffer (or fetches from URL) back to a Blob with target MIME type.
   */
  async function decryptArrayBuffer(buffer, key, mimeType = 'application/octet-stream', onProgress) {
    const u8 = new Uint8Array(buffer);
    const { chunkSize, plaintextLength, baseNonce } = parseHeader(u8.subarray(0, HEADER_SIZE));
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
      const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv }, key, slice);
      outParts.push(new Uint8Array(plain));
      readPos += encLen;
      if (onProgress && (i % 16 === 0 || i === totalChunks - 1)) {
        onProgress((i + 1) / totalChunks);
      }
      if (encLen > encChunkFull) break;
    }

    return new Blob(outParts, { type: mimeType });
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
    toBase64,
    fromBase64,
    randomBytes,
    deriveKey,
    computeVerifier,
    verifyPassphrase,
    encryptBlob,
    decryptArrayBuffer,
    makeEncryptedThumbnail
  };
})();
