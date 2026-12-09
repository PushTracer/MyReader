package com.myreader.feature.audio

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.myreader.core.memory.SafeBitmapDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.Charset

data class AudioChapter(
    val index: Int,
    val title: String,
    val startMs: Long
)

data class AudiobookMetadata(
    val title: String,
    val artist: String,
    val durationMs: Long,
    val coverBitmap: Bitmap?,
    val chapters: List<AudioChapter>
)

/**
 * Pure-Kotlin audiobook metadata + MP4/M4B Nero `chpl` chapter parser.
 */
object AudiobookEngine {

    suspend fun inspect(
        context: Context,
        file: File?,
        uri: Uri?,
        fallbackTitle: String
    ): AudiobookMetadata = withContext(Dispatchers.IO) {
        var title = fallbackTitle
        var artist = "有声书"
        var duration = 0L
        var cover: Bitmap? = null

        val retriever = MediaMetadataRetriever()
        runCatching {
            when {
                uri != null -> retriever.setDataSource(context, uri)
                file != null && file.isFile -> retriever.setDataSource(file.absolutePath)
                else -> return@runCatching
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() }
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { artist = it }
            duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            retriever.embeddedPicture?.let { art ->
                cover = SafeBitmapDecoder.decodeByteArray(
                    bytes = art,
                    maxWidth = 1024,
                    maxHeight = 1024,
                    maxPixels = 1_048_576
                )
            }
        }
        runCatching { retriever.release() }

        val chapters = if (file != null && file.isFile && file.length() in 16L..(256L * 1024L * 1024L)) {
            runCatching { parseM4bChapters(file) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        AudiobookMetadata(
            title = title,
            artist = artist,
            durationMs = duration,
            coverBitmap = cover,
            chapters = chapters
        )
    }

    fun parseM4bChapters(file: File): List<AudioChapter> {
        val lower = file.name.lowercase()
        if (!lower.endsWith(".m4b") && !lower.endsWith(".m4a") && !lower.endsWith(".mp4")) {
            return emptyList()
        }
        // Only scan metadata atoms near the head/tail up to 8 MB to stay fast and memory safe
        val size = file.length()
        if (size <= 0L) return emptyList()
        val headBytes = file.inputStream().use { inp ->
            val cap = minOf(size, 6L * 1024L * 1024L).toInt()
            val buf = ByteArray(cap)
            var off = 0
            while (off < cap) {
                val n = inp.read(buf, off, cap - off)
                if (n < 0) break
                off += n
            }
            if (off == buf.size) buf else buf.copyOf(off)
        }
        return parseM4bChapters(headBytes)
    }

    /**
     * Parses MP4/M4B Nero `chpl` atom entries:
     * box header(8) + version(1) + flags(3) + reserved(4) + count(1)
     * followed by entries of: startTime100ns(8 bytes BE) + titleLen(1 byte) + utf8Title
     */
    fun parseM4bChapters(bytes: ByteArray): List<AudioChapter> {
        val marker = "chpl".toByteArray(Charsets.US_ASCII)
        var found = -1
        for (i in 4..(bytes.size - 16)) {
            if (bytes[i] == marker[0] && bytes[i + 1] == marker[1] &&
                bytes[i + 2] == marker[2] && bytes[i + 3] == marker[3]
            ) {
                found = i - 4
                break
            }
        }
        if (found < 0 || found + 17 > bytes.size) return emptyList()

        fun u32be(off: Int): Long = ((bytes[off].toLong() and 0xFF) shl 24) or
            ((bytes[off + 1].toLong() and 0xFF) shl 16) or
            ((bytes[off + 2].toLong() and 0xFF) shl 8) or
            (bytes[off + 3].toLong() and 0xFF)

        fun u64be(off: Int): Long {
            var v = 0L
            for (k in 0..7) {
                v = (v shl 8) or (bytes[off + k].toLong() and 0xFF)
            }
            return v
        }

        val boxSize = u32be(found)
        val boxEnd = (found.toLong() + boxSize).coerceAtMost(bytes.size.toLong()).toInt()
        if (boxEnd <= found + 17) return emptyList()

        val version = bytes[found + 8].toInt() and 0xFF
        var cursor = found + 12
        val count: Int = if (version == 1) {
            if (cursor + 5 > boxEnd) return emptyList()
            cursor += 4 // reserved
            bytes[cursor++].toInt() and 0xFF
        } else {
            if (cursor + 1 > boxEnd) return emptyList()
            bytes[cursor++].toInt() and 0xFF
        }

        val chapters = mutableListOf<AudioChapter>()
        for (idx in 0 until count) {
            if (cursor + 9 > boxEnd) break
            val start100ns = u64be(cursor)
            cursor += 8
            val titleLen = bytes[cursor++].toInt() and 0xFF
            if (cursor + titleLen > boxEnd) break
            val chTitle = String(bytes, cursor, titleLen, Charset.forName("UTF-8")).trim()
            cursor += titleLen
            chapters.add(
                AudioChapter(
                    index = idx,
                    title = chTitle.ifBlank { "第 ${idx + 1} 章" },
                    startMs = (start100ns / 10_000L).coerceAtLeast(0L)
                )
            )
        }
        return chapters
    }
}
