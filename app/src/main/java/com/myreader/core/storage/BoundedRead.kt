package com.myreader.core.storage

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** Enforce the limit on decompressed bytes even when an archive entry has no declared size. */
internal fun InputStream.readBoundedBytes(maxBytes: Int): ByteArray {
    require(maxBytes >= 0)
    val output = ByteArrayOutputStream(minOf(8192, maxBytes))
    val chunk = ByteArray(16384)
    while (true) {
        val n = read(chunk, 0, minOf(chunk.size.toLong(), maxBytes.toLong() - output.size() + 1).toInt())
        if (n < 0) return output.toByteArray()
        if (n == 0 || n > maxBytes - output.size()) throw IOException("文档内容超出安全读取范围，请尝试拆分文件")
        output.write(chunk, 0, n)
    }
}
