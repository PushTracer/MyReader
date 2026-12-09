package com.myreader.core.lan

import com.myreader.core.storage.MediaType
import java.io.BufferedInputStream
import java.io.BufferedOutputStream

internal fun readAsciiLine(input: BufferedInputStream): String? {
    val sb = StringBuilder()
    var prev = -1
    while (true) {
        val ch = input.read()
        if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
        if (ch == '\n'.code) {
            if (prev == '\r'.code && sb.isNotEmpty()) sb.deleteCharAt(sb.length - 1)
            return sb.toString()
        }
        sb.append(ch.toChar())
        prev = ch
        if (sb.length > 8192) return sb.toString()
    }
}

internal fun guessMimeType(type: MediaType, name: String): String {
    val lower = name.lowercase()
    return when (type) {
        MediaType.PDF -> "application/pdf"
        MediaType.IMAGE -> when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            else -> "image/jpeg"
        }
        MediaType.TEXT -> "text/plain; charset=utf-8"
        MediaType.EPUB -> "application/epub+zip"
        MediaType.WORD -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        MediaType.PPT -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        MediaType.COMIC -> "application/vnd.comicbook+zip"
        MediaType.VIDEO -> when {
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            else -> "video/mp4"
        }
        MediaType.AUDIO -> when {
            lower.endsWith(".m4b") || lower.endsWith(".m4a") || lower.endsWith(".aac") -> "audio/mp4"
            lower.endsWith(".ogg") -> "audio/ogg"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".flac") -> "audio/flac"
            else -> "audio/mpeg"
        }
    }
}

internal fun writeJsonResponse(output: BufferedOutputStream, code: Int, reason: String, body: String) {
    writeSimpleResponse(output, code, reason, "application/json; charset=utf-8", body)
}

internal fun writeSimpleResponse(output: BufferedOutputStream, code: Int, reason: String, contentType: String, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val header = buildString {
        append("HTTP/1.1 $code $reason\r\n")
        append("Content-Type: $contentType\r\n")
        append("Content-Length: ${bytes.size}\r\n")
        append("X-Content-Type-Options: nosniff\r\n")
        append("Connection: close\r\n\r\n")
    }
    output.write(header.toByteArray(Charsets.US_ASCII))
    output.write(bytes)
}

internal fun readBodyBytes(input: BufferedInputStream, headers: Map<String, String>, maxBytes: Int): ByteArray {
    val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, maxBytes) ?: 0
    if (contentLen == 0) return ByteArray(0)
    val buf = ByteArray(contentLen)
    var offset = 0
    while (offset < contentLen) {
        val r = input.read(buf, offset, contentLen - offset)
        if (r <= 0) break
        offset += r
    }
    return if (offset == contentLen) buf else buf.copyOf(offset)
}
