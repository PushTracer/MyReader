package com.myreader.core.privacy

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * High-performance chunked AES-256-GCM streaming encryption format (`MRV1`).
 *
 * Binary layout:
 * - [0..3]   Magic "MRV1"
 * - [4..7]   Plaintext chunk size in bytes (default 65536 = 64KB)
 * - [8..15]  Total plaintext length (Long, big-endian)
 * - [16..27] 12-byte random base nonce
 * - [28..31] Reserved (0)
 * - [32..]   Sequence of authenticated chunks: each chunk i has length
 *            `min(chunkSize, remainingPlaintext) + 16` (128-bit GCM auth tag).
 *
 * Enables O(1) random seek decryption for 4GB+ encrypted videos and large PDFs
 * directly in RAM with ZERO temporary plaintext files written to disk.
 */
object ChunkedAesCrypto {

    private val MAGIC = byteArrayOf('M'.code.toByte(), 'R'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    const val HEADER_SIZE = 32
    const val DEFAULT_CHUNK_SIZE = 64 * 1024
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val NONCE_BYTES = 12
    const val FLAG_HEADER_AAD = 1

    data class MrvHeader(
        val chunkSize: Int,
        val plaintextLength: Long,
        val baseNonce: ByteArray,
        val flags: Int,
        val rawHeader: ByteArray
    ) {
        val usesHeaderAad: Boolean get() = (flags and FLAG_HEADER_AAD) != 0
    }

    private val CLOUD_STATIC_SALT = "MyReader.ZeroKnowledge.CloudVault.v1".toByteArray(Charsets.UTF_8)

    /**
     * Derives a deterministic 256-bit AES key from a user cloud passphrase so encrypted `.mrv` blobs
     * can be viewed & streamed across any of the user's devices without exporting device Keystore keys.
     */
    fun deriveKeyFromPassphrase(passphrase: String, salt: ByteArray = CLOUD_STATIC_SALT): SecretKey {
        require(passphrase.isNotEmpty()) { "请输入云端加密口令" }
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 65_536, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val encoded = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(encoded, "AES")
    }

    /**
     * Streams an encrypted `.mrv` file from `sourceKey` into a newly encrypted `.mrv` stream under `targetKey`
     * completely in memory (64KB buffer) with ZERO plaintext ever written to disk.
     */
    fun reEncryptFileToStream(
        sourceEncryptedFile: File,
        sourceKey: SecretKey,
        output: OutputStream,
        targetKey: SecretKey,
        targetBaseNonce: ByteArray? = null
    ) {
        RandomAccessDecryptor(sourceEncryptedFile, sourceKey).use { dec ->
            val pipeInput = object : InputStream() {
                private var pos = 0L
                override fun read(): Int {
                    val one = ByteArray(1)
                    val n = read(one, 0, 1)
                    return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= dec.plaintextLength) return -1
                    val n = dec.readAt(pos, b, off, len)
                    if (n > 0) pos += n
                    return n
                }
            }
            encryptStream(pipeInput, output, dec.plaintextLength, targetKey, dec.chunkSize, targetBaseNonce)
        }
    }

    fun encryptBytes(plain: ByteArray, key: SecretKey): ByteArray {
        val out = java.io.ByteArrayOutputStream(HEADER_SIZE + plain.size + 64)
        encryptStream(java.io.ByteArrayInputStream(plain), out, plain.size.toLong(), key)
        return out.toByteArray()
    }

    fun decryptBytes(cipherBytes: ByteArray, key: SecretKey): ByteArray {
        val hdr = parseHeaderInfo(cipherBytes)
        val result = java.io.ByteArrayOutputStream(hdr.plaintextLength.toInt().coerceAtLeast(0))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        var chunkIdx = 0L
        var plainCursor = 0L
        var cipherCursor = HEADER_SIZE
        while (plainCursor < hdr.plaintextLength && cipherCursor < cipherBytes.size) {
            val expectedPlain = minOf(hdr.chunkSize.toLong(), hdr.plaintextLength - plainCursor).toInt()
            val expectedCipher = expectedPlain + GCM_TAG_BYTES
            require(cipherCursor + expectedCipher <= cipherBytes.size) { "加密数据不完整" }
            val nonce = deriveChunkNonce(hdr.baseNonce, chunkIdx)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
            if (hdr.usesHeaderAad) {
                cipher.updateAAD(hdr.rawHeader)
            }
            result.write(cipher.doFinal(cipherBytes, cipherCursor, expectedCipher))
            plainCursor += expectedPlain
            cipherCursor += expectedCipher
            chunkIdx++
        }
        return result.toByteArray()
    }

    /**
     * Parses a 32-byte `MRV1` header into structured header info including AAD flags.
     */
    fun parseHeaderInfo(headerBytes: ByteArray): MrvHeader {
        require(headerBytes.size >= HEADER_SIZE) { "加密头不完整" }
        val rawHeader = headerBytes.copyOfRange(0, HEADER_SIZE)
        val bb = ByteBuffer.wrap(rawHeader)
        val magic = ByteArray(4).also { bb.get(it) }
        require(magic.contentEquals(MAGIC)) { "无效的 MyReader 加密头" }
        val chunkSize = bb.int
        require(chunkSize > 0) { "无效的加密分块大小" }
        val plainLen = bb.long
        require(plainLen >= 0L) { "无效的加密文件长度" }
        val baseNonce = ByteArray(NONCE_BYTES).also { bb.get(it) }
        val flags = bb.int
        return MrvHeader(chunkSize, plainLen, baseNonce, flags, rawHeader)
    }

    /**
     * Parses a 32-byte `MRV1` header into `(chunkSize, plaintextLength, baseNonce)`.
     */
    fun parseHeader(headerBytes: ByteArray): Triple<Int, Long, ByteArray> {
        val info = parseHeaderInfo(headerBytes)
        return Triple(info.chunkSize, info.plaintextLength, info.baseNonce)
    }

    fun encryptStream(
        input: InputStream,
        output: OutputStream,
        plaintextLength: Long,
        key: SecretKey,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        baseNonceOverride: ByteArray? = null
    ) {
        encryptStreamInternal(
            input = input,
            output = output,
            plaintextLength = plaintextLength,
            key = key,
            chunkSize = chunkSize,
            useHeaderAad = true,
            baseNonceOverride = baseNonceOverride
        )
    }

    internal fun encryptStreamLegacyWithoutAad(
        input: InputStream,
        output: OutputStream,
        plaintextLength: Long,
        key: SecretKey,
        chunkSize: Int = DEFAULT_CHUNK_SIZE
    ) {
        encryptStreamInternal(
            input = input,
            output = output,
            plaintextLength = plaintextLength,
            key = key,
            chunkSize = chunkSize,
            useHeaderAad = false,
            baseNonceOverride = null
        )
    }

    private fun encryptStreamInternal(
        input: InputStream,
        output: OutputStream,
        plaintextLength: Long,
        key: SecretKey,
        chunkSize: Int,
        useHeaderAad: Boolean,
        baseNonceOverride: ByteArray?
    ) {
        val baseNonce = baseNonceOverride?.also {
            require(it.size == NONCE_BYTES) { "Invalid base nonce length" }
        }?.copyOf() ?: ByteArray(NONCE_BYTES).also { SecureRandom().nextBytes(it) }
        val flags = if (useHeaderAad) FLAG_HEADER_AAD else 0
        val header = ByteBuffer.allocate(HEADER_SIZE)
            .put(MAGIC)
            .putInt(chunkSize)
            .putLong(plaintextLength)
            .put(baseNonce)
            .putInt(flags)
            .array()
        output.write(header)

        val plainBuf = ByteArray(chunkSize)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        var chunkIndex = 0L

        while (true) {
            val read = readFullyChunk(input, plainBuf)
            if (read <= 0) break
            val nonce = deriveChunkNonce(baseNonce, chunkIndex)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
            if (useHeaderAad) {
                cipher.updateAAD(header)
            }
            val encrypted = cipher.doFinal(plainBuf, 0, read)
            output.write(encrypted)
            chunkIndex++
        }
        output.flush()
    }

    fun decryptFileToStream(
        encryptedFile: File,
        output: OutputStream,
        key: SecretKey
    ) {
        RandomAccessDecryptor(encryptedFile, key).use { dec ->
            val buf = ByteArray(dec.chunkSize)
            var pos = 0L
            while (pos < dec.plaintextLength) {
                val read = dec.readAt(pos, buf, 0, buf.size)
                if (read <= 0) break
                output.write(buf, 0, read)
                pos += read
            }
            output.flush()
        }
    }

    private fun readFullyChunk(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    internal fun deriveChunkNonce(baseNonce: ByteArray, chunkIndex: Long): ByteArray {
        val nonce = baseNonce.copyOf()
        // XOR big-endian chunkIndex into the last 8 bytes of the 12-byte base nonce
        for (i in 0 until 8) {
            val shift = (7 - i) * 8
            nonce[4 + i] = (nonce[4 + i].toInt() xor ((chunkIndex ushr shift) and 0xFFL).toInt()).toByte()
        }
        return nonce
    }

    /**
     * Thread-safe O(1) random-access chunk decryptor with single-chunk hot cache.
     */
    class RandomAccessDecryptor(
        file: File,
        private val key: SecretKey
    ) : Closeable {
        private val raf = RandomAccessFile(file, "r")
        val chunkSize: Int
        val plaintextLength: Long
        private val baseNonce: ByteArray
        private val headerBytes: ByteArray
        private val usesHeaderAad: Boolean
        private val cipherChunkStride: Long

        private var cachedChunkIndex: Long = -1L
        private var cachedPlainChunk: ByteArray = ByteArray(0)

        init {
            headerBytes = ByteArray(HEADER_SIZE)
            raf.readFully(headerBytes)
            val hdr = parseHeaderInfo(headerBytes)
            chunkSize = hdr.chunkSize
            plaintextLength = hdr.plaintextLength
            baseNonce = hdr.baseNonce
            usesHeaderAad = hdr.usesHeaderAad
            cipherChunkStride = chunkSize.toLong() + GCM_TAG_BYTES.toLong()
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
            val expectedCipherLen = expectedPlainLen + GCM_TAG_BYTES
            val fileOffset = HEADER_SIZE.toLong() + chunkIndex * cipherChunkStride

            val cipherBytes = ByteArray(expectedCipherLen)
            raf.seek(fileOffset)
            raf.readFully(cipherBytes)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val nonce = deriveChunkNonce(baseNonce, chunkIndex)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
            if (usesHeaderAad) {
                cipher.updateAAD(headerBytes)
            }
            val decrypted = cipher.doFinal(cipherBytes)

            cachedChunkIndex = chunkIndex
            cachedPlainChunk = decrypted
            return decrypted
        }

        override fun close() {
            cachedPlainChunk.fill(0)
            cachedChunkIndex = -1L
            runCatching { raf.close() }
        }
    }
}
