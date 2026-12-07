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
 * (e.g., GitHub Cloud Storage or LAN Vault), decrypting 64KB chunks on the fly in RAM with ZERO plaintext written to disk.
 * Falls back transparently to full-body download into RAM if the server does not support HTTP 206 Range.
 */
class RemoteEncryptedChunkReader(
    private val url: String,
    private val secretKey: SecretKey,
    private val headers: Map<String, String> = emptyMap(),
    private val httpClient: OkHttpClient = defaultClient
) : Closeable {

    var chunkSize: Int = ChunkedAesCrypto.DEFAULT_CHUNK_SIZE
        private set
    var plaintextLength: Long = 0L
        private set
    private var baseNonce: ByteArray = ByteArray(ChunkedAesCrypto.NONCE_BYTES)
    private var cipherChunkStride: Long = 0L

    private var cachedChunkIndex: Long = -1L
    private var cachedPlainChunk: ByteArray = ByteArray(0)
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
            val (cs, pLen, nonce) = ChunkedAesCrypto.parseHeader(bytes)
            chunkSize = cs
            plaintextLength = pLen
            baseNonce = nonce
            cipherChunkStride = cs.toLong() + ChunkedAesCrypto.GCM_TAG_BYTES.toLong()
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
        if (chunkIndex == cachedChunkIndex) return cachedPlainChunk

        val plainStart = chunkIndex * chunkSize
        val expectedPlainLen = minOf(chunkSize.toLong(), plaintextLength - plainStart).toInt()
        val expectedCipherLen = expectedPlainLen + ChunkedAesCrypto.GCM_TAG_BYTES
        val cipherStart = ChunkedAesCrypto.HEADER_SIZE.toLong() + chunkIndex * cipherChunkStride
        val cipherEnd = cipherStart + expectedCipherLen - 1L

        val fallback = fullCipherFallback
        val cipherBytes = if (fallback != null) {
            fallback.copyOfRange(cipherStart.toInt(), (cipherEnd + 1L).toInt())
        } else {
            val req = buildRequest(url).header("Range", "bytes=$cipherStart-$cipherEnd").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("分片读取失败 HTTP ${resp.code}")
                val body = resp.body?.bytes() ?: error("空分片")
                if (resp.code == 200 && body.size > expectedCipherLen) {
                    fullCipherFallback = body
                    body.copyOfRange(cipherStart.toInt(), (cipherEnd + 1L).toInt())
                } else {
                    body
                }
            }
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val nonce = ChunkedAesCrypto.deriveChunkNonce(baseNonce, chunkIndex)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(ChunkedAesCrypto.GCM_TAG_BITS, nonce))
        val decrypted = cipher.doFinal(cipherBytes)

        cachedChunkIndex = chunkIndex
        cachedPlainChunk = decrypted
        return decrypted
    }

    private fun buildRequest(targetUrl: String): Request.Builder {
        val builder = Request.Builder().url(targetUrl).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder
    }

    override fun close() {
        cachedPlainChunk.fill(0)
        cachedChunkIndex = -1L
        fullCipherFallback = null
    }

    companion object {
        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
