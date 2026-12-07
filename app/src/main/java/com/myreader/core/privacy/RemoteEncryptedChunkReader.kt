package com.myreader.core.privacy

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Streams and random-seeks an AES-256-GCM chunked `.mrv` file directly over HTTP/HTTPS `Range` requests
 * (e.g., GitHub Cloud Storage or LAN Vault), decrypting chunks on the fly in RAM with ZERO plaintext written to disk.
 * Coalesces sequential reads into 512KB-1MB HTTP Range fetches, reuses a single Cipher instance,
 * and falls back transparently to full-body download into RAM if the server does not support HTTP 206 Range.
 */
class RemoteEncryptedChunkReader(
    private val url: String,
    private val secretKey: SecretKey,
    private val headers: Map<String, String> = emptyMap(),
    private val httpClient: OkHttpClient = defaultClient,
    private val dynamicHeadersProvider: (() -> Map<String, String>)? = null
) : Closeable {

    var chunkSize: Int = ChunkedAesCrypto.DEFAULT_CHUNK_SIZE
        private set
    var plaintextLength: Long = 0L
        private set
    private var baseNonce: ByteArray = ByteArray(ChunkedAesCrypto.NONCE_BYTES)
    private var headerRaw: ByteArray = ByteArray(0)
    private var usesHeaderAad: Boolean = false
    private var cipherChunkStride: Long = 0L
    private var totalChunks: Long = 0L

    private val decryptCipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val plainChunkCache = object : LinkedHashMap<Long, ByteArray>(MAX_CACHED_CHUNKS + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>): Boolean {
            if (size > MAX_CACHED_CHUNKS) {
                eldest.value.fill(0)
                return true
            }
            return false
        }
    }
    private var lastFetchedEndChunk: Long = -2L
    private var sequentialStreak: Int = 0
    private var fullCipherFallback: ByteArray? = null

    fun open(): Long {
        val headerReq = buildRequest(url).header("Range", "bytes=0-${ChunkedAesCrypto.HEADER_SIZE - 1}").build()
        httpClient.newCall(headerReq).execute().use { resp ->
            if (!resp.isSuccessful) error("无法读取云端加密文件 HTTP ${resp.code}")
            val bytes = resp.body?.bytes() ?: error("空响应体")
            if (resp.code == 200 && bytes.size > ChunkedAesCrypto.HEADER_SIZE) {
                // Server ignored Range and returned the full ciphertext body
                fullCipherFallback = bytes
            }
            val hdr = ChunkedAesCrypto.parseHeaderInfo(bytes)
            chunkSize = hdr.chunkSize
            plaintextLength = hdr.plaintextLength
            baseNonce = hdr.baseNonce
            headerRaw = hdr.rawHeader
            usesHeaderAad = hdr.usesHeaderAad
            cipherChunkStride = hdr.chunkSize.toLong() + ChunkedAesCrypto.GCM_TAG_BYTES.toLong()
            totalChunks = if (plaintextLength <= 0L) 0L else (plaintextLength + chunkSize - 1L) / chunkSize
        }
        return plaintextLength
    }

    @Synchronized
    fun readAt(position: Long, dest: ByteArray, destOffset: Int, length: Int): Int {
        if (position >= plaintextLength || length <= 0) return -1
        val toRead = minOf(length.toLong(), plaintextLength - position).toInt()
        var copied = 0
        var cursor = position

        while (copied < toRead) {
            val chunkIdx = cursor / chunkSize
            val offsetInChunk = (cursor % chunkSize).toInt()
            val plainChunk = loadChunk(chunkIdx)
            val available = plainChunk.size - offsetInChunk
            if (available <= 0) break
            val step = minOf(available, toRead - copied)
            System.arraycopy(plainChunk, offsetInChunk, dest, destOffset + copied, step)
            copied += step
            cursor += step
        }
        return if (copied == 0) -1 else copied
    }

    private fun loadChunk(chunkIndex: Long): ByteArray {
        plainChunkCache[chunkIndex]?.let { return it }

        val fallback = fullCipherFallback
        if (fallback != null) {
            return decryptAndCacheSlice(chunkIndex, fallback, baseOffset = 0L, chunkStartIndex = 0L, isFullFile = true)
        }

        // Coalesce sequential reads into 512KB (8 chunks) -> 1MB (16 chunks) HTTP Range requests.
        val isSequential = chunkIndex == lastFetchedEndChunk + 1L
        sequentialStreak = if (isSequential) (sequentialStreak + 1).coerceAtMost(4) else 0
        val desiredPlainWindowBytes = if (sequentialStreak >= 1) MAX_PREFETCH_BYTES else INITIAL_PREFETCH_BYTES
        val chunksPerFetch = (desiredPlainWindowBytes / chunkSize.coerceAtLeast(1))
            .coerceIn(1, MAX_CACHED_CHUNKS)
        val endChunk = (chunkIndex + chunksPerFetch.toLong() - 1L).coerceAtMost((totalChunks - 1L).coerceAtLeast(chunkIndex))

        val cipherStart = ChunkedAesCrypto.HEADER_SIZE.toLong() + chunkIndex * cipherChunkStride
        val lastPlainStart = endChunk * chunkSize
        val lastPlainLen = minOf(chunkSize.toLong(), plaintextLength - lastPlainStart).toInt()
        val lastCipherLen = lastPlainLen + ChunkedAesCrypto.GCM_TAG_BYTES
        val cipherEnd = ChunkedAesCrypto.HEADER_SIZE.toLong() + endChunk * cipherChunkStride + lastCipherLen - 1L

        val req = buildRequest(url).header("Range", "bytes=$cipherStart-$cipherEnd").build()
        val batchBytes = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("分片读取失败 HTTP ${resp.code}")
            val body = resp.body?.bytes() ?: error("空分片")
            if (resp.code == 200 && cipherStart > 0L && body.size >= cipherEnd + 1L) {
                fullCipherFallback = body
                return decryptAndCacheSlice(chunkIndex, body, baseOffset = 0L, chunkStartIndex = 0L, isFullFile = true)
            }
            body
        }

        var firstPlain: ByteArray? = null
        for (idx in chunkIndex..endChunk) {
            val relCipherStart = ((idx - chunkIndex) * cipherChunkStride).toInt()
            val plainStart = idx * chunkSize
            val expectedPlainLen = minOf(chunkSize.toLong(), plaintextLength - plainStart).toInt()
            val expectedCipherLen = expectedPlainLen + ChunkedAesCrypto.GCM_TAG_BYTES
            if (relCipherStart + expectedCipherLen > batchBytes.size) {
                if (idx == chunkIndex) {
                    error("分片长度不足: expected=${relCipherStart + expectedCipherLen}, actual=${batchBytes.size}")
                }
                break
            }
            val decrypted = decryptChunk(idx, batchBytes, relCipherStart, expectedCipherLen)
            plainChunkCache[idx] = decrypted
            if (idx == chunkIndex) firstPlain = decrypted
            lastFetchedEndChunk = idx
        }
        return firstPlain ?: error("无法解密分片 $chunkIndex")
    }

    private fun decryptAndCacheSlice(
        chunkIndex: Long,
        source: ByteArray,
        baseOffset: Long,
        chunkStartIndex: Long,
        isFullFile: Boolean
    ): ByteArray {
        val plainStart = chunkIndex * chunkSize
        val expectedPlainLen = minOf(chunkSize.toLong(), plaintextLength - plainStart).toInt()
        val expectedCipherLen = expectedPlainLen + ChunkedAesCrypto.GCM_TAG_BYTES
        val offset = if (isFullFile) {
            (ChunkedAesCrypto.HEADER_SIZE.toLong() + chunkIndex * cipherChunkStride).toInt()
        } else {
            (baseOffset + (chunkIndex - chunkStartIndex) * cipherChunkStride).toInt()
        }
        val decrypted = decryptChunk(chunkIndex, source, offset, expectedCipherLen)
        plainChunkCache[chunkIndex] = decrypted
        return decrypted
    }

    private fun decryptChunk(chunkIndex: Long, cipherBuf: ByteArray, offset: Int, length: Int): ByteArray {
        val nonce = ChunkedAesCrypto.deriveChunkNonce(baseNonce, chunkIndex)
        decryptCipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(ChunkedAesCrypto.GCM_TAG_BITS, nonce))
        if (usesHeaderAad) {
            decryptCipher.updateAAD(headerRaw)
        }
        return decryptCipher.doFinal(cipherBuf, offset, length)
    }

    private fun buildRequest(targetUrl: String): Request.Builder {
        val builder = Request.Builder().url(targetUrl).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        dynamicHeadersProvider?.invoke()?.forEach { (k, v) -> builder.header(k, v) }
        return builder
    }

    override fun close() {
        plainChunkCache.values.forEach { it.fill(0) }
        plainChunkCache.clear()
        lastFetchedEndChunk = -2L
        sequentialStreak = 0
        fullCipherFallback = null
    }

    companion object {
        private const val INITIAL_PREFETCH_BYTES = 512 * 1024
        private const val MAX_PREFETCH_BYTES = 1024 * 1024
        private const val MAX_CACHED_CHUNKS = 16

        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
