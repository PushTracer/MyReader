package com.myreader.core.storage

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal object ContentFingerprint {
    private const val BUFFER_SIZE = 128 * 1024
    private const val HEX = "0123456789abcdef"

    fun sha256(file: File, checkActive: () -> Unit = {}): String {
        checkActive()
        val path = file.toPath()
        val before = readRegularAttrs(path)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var totalRead = 0L
        val after = openRead(path).use { input ->
            while (true) {
                checkActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) {
                    digest.update(buffer, 0, n)
                    totalRead += n
                    if (totalRead > before.size()) throw IOException("File changed during read: $path")
                }
            }
            checkActive()
            readRegularAttrs(path)
        }
        if (totalRead != before.size() || before.size() != after.size() ||
            before.lastModifiedTime() != after.lastModifiedTime() || before.fileKey() != after.fileKey()
        ) throw IOException("File changed during read: $path")
        return digest.digest().toHexLower()
    }

    private fun readRegularAttrs(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).also {
            if (it.isSymbolicLink || !it.isRegularFile) throw IOException("Unsupported file: $path")
        }

    private fun openRead(path: Path): InputStream = try {
        Files.newInputStream(path, READ, NOFOLLOW_LINKS)
    } catch (_: UnsupportedOperationException) {
        Files.newInputStream(path, READ)
    }

    private fun ByteArray.toHexLower(): String = String(CharArray(size * 2) { i ->
        val b = this[i ushr 1].toInt()
        HEX[if (i and 1 == 0) (b ushr 4) and 0xF else b and 0xF]
    })
}
