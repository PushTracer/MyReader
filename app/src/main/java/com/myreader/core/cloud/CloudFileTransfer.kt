package com.myreader.core.cloud

import com.myreader.core.privacy.ChunkedAesCrypto
import com.myreader.core.privacy.ChunkedAesCrypto.DEFAULT_CHUNK_SIZE
import com.myreader.core.privacy.ChunkedAesCrypto.GCM_TAG_BITS
import com.myreader.core.privacy.ChunkedAesCrypto.GCM_TAG_BYTES
import com.myreader.core.privacy.ChunkedAesCrypto.HEADER_SIZE
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun streamingAssetBody(length: Long, write: (OutputStream) -> Unit): RequestBody = object : RequestBody() {
    override fun contentType() = ASSET_ACCEPT.toMediaType()
    override fun contentLength() = length
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) = write(sink.outputStream())
}

internal inline fun <T> writeCloudFile(destination: File, write: (OutputStream) -> T): T {
    val parent = checkNotNull(destination.absoluteFile.parentFile)
    check(parent.isDirectory || parent.mkdirs()) { "无法创建下载目录" }
    val temporary = Files.createTempFile(parent.toPath(), ".myreader-", ".part")
    try {
        val result = Files.newOutputStream(temporary).use(write)
        commitCloudFile(temporary.toFile(), destination)
        return result
    } finally {
        Files.deleteIfExists(temporary)
    }
}

internal fun commitCloudFile(temporary: File, destination: File) {
    Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

internal fun copyCloudBytes(input: InputStream, destination: OutputStream, length: Long, checkActive: () -> Unit = {}) {
    val buffer = ByteArray(64 * 1024)
    var remaining = length
    while (remaining > 0) {
        checkActive()
        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (read == -1) throw IOException("GitHub 下载内容不完整")
        destination.write(buffer, 0, read)
        remaining -= read
    }
    if (input.read() != -1) throw IOException("GitHub 下载长度与清单不匹配")
}

internal fun mrvLength(plainLength: Long, chunkSize: Int): Long {
    require(plainLength >= 0 && chunkSize in 1..MAX_MRV_CHUNK_SIZE) { "无效的 MRV1 分块或长度" }
    val chunks = if (plainLength == 0L) 0L else (plainLength - 1) / chunkSize + 1
    return Math.addExact(Math.addExact(HEADER_SIZE.toLong(), plainLength), Math.multiplyExact(chunks, GCM_TAG_BYTES.toLong()))
}

internal fun localMrvLength(file: File): Long = file.inputStream().use { input ->
    val header = ChunkedAesCrypto.parseHeaderInfo(ByteArray(HEADER_SIZE).also { DataInputStream(input).readFully(it) })
    mrvLength(header.plaintextLength, header.chunkSize).also {
        check(file.length() == it) { "本地 MRV1 文件不完整" }
    }
}

internal inline fun <T> readMrv(input: InputStream, key: SecretKey, consume: (InputStream, Long) -> T): T {
    return MrvPlainInput(input, key).use { cipherStream ->
        val result = consume(cipherStream, cipherStream.length)
        check(cipherStream.read() == -1 && input.read() == -1) { "MRV1 文件长度不匹配" }
        result
    }
}

internal fun rekeyCloudMrv(input: InputStream, output: OutputStream, cloudKey: SecretKey, localKey: SecretKey): Long =
    readMrv(input, cloudKey) { plain, length ->
        ChunkedAesCrypto.encryptStream(plain, output, length, localKey, DEFAULT_CHUNK_SIZE)
        length
    }

private const val MAX_MRV_CHUNK_SIZE = 8 * 1024 * 1024

internal class MrvPlainInput(input: InputStream, private val key: SecretKey) : InputStream() {
    private val source = DataInputStream(input)
    private val header = ChunkedAesCrypto.parseHeaderInfo(ByteArray(HEADER_SIZE).also(source::readFully))
    val length: Long get() = header.plaintextLength
    private val encrypted: ByteArray
    private val plain: ByteArray
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var chunkIndex = 0L
    private var remaining = length
    private var offset = 0
    private var availableBytes = 0

    init {
        mrvLength(length, header.chunkSize)
        val bufferSize = minOf(length, header.chunkSize.toLong()).toInt()
        encrypted = ByteArray(bufferSize + GCM_TAG_BYTES)
        plain = ByteArray(bufferSize)
    }

    private fun loadChunk(): Boolean {
        if (offset < availableBytes) return true
        if (remaining == 0L) return false
        val size = minOf(remaining, header.chunkSize.toLong()).toInt()
        source.readFully(encrypted, 0, size + GCM_TAG_BYTES)
        val nonce = ChunkedAesCrypto.deriveChunkNonce(header.baseNonce, chunkIndex++)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (header.usesHeaderAad) cipher.updateAAD(header.rawHeader)
        availableBytes = cipher.doFinal(encrypted, 0, size + GCM_TAG_BYTES, plain)
        offset = 0
        remaining -= size
        return true
    }

    override fun read(): Int = if (loadChunk()) plain[offset++].toInt() and 0xff else -1

    override fun read(buffer: ByteArray, start: Int, length: Int): Int {
        if (start < 0 || length < 0 || start > buffer.size - length) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (!loadChunk()) return -1
        val read = minOf(length, availableBytes - offset)
        plain.copyInto(buffer, start, offset, offset + read)
        offset += read
        return read
    }

    override fun close() {
        plain.fill(0)
    }
}

internal fun verifyCloudLength(actual: Long, expected: Long) {
    if (actual != expected) throw IOException("GitHub 下载内容不完整")
}
