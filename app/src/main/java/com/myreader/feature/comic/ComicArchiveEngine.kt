package com.myreader.feature.comic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.myreader.core.storage.LocalLibraryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Zero-extraction high-performance CBZ / ZIP comic & manga archive engine.
 * Reads pages directly from the ZIP stream with natural filename ordering and bounded memory LRU cache.
 */
class ComicArchiveEngine(private val archiveFile: File) : Closeable {

    private val zipFile: ZipFile = ZipFile(archiveFile)
    private val imageEntries: List<ZipEntry> = scanImageEntries(zipFile)

    private val pageCache = object : LinkedHashMap<String, Bitmap>(10, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean {
            return size > 8
        }
    }

    val pageCount: Int get() = imageEntries.size

    fun pageName(index: Int): String = imageEntries.getOrNull(index)?.name?.substringAfterLast('/') ?: ""

    suspend fun renderPage(index: Int, maxWidthPx: Int): Bitmap? = withContext(Dispatchers.IO) {
        val entry = imageEntries.getOrNull(index) ?: return@withContext null
        val targetW = maxWidthPx.coerceIn(480, 2400)
        val cacheKey = "${index}_$targetW"
        synchronized(pageCache) {
            pageCache[cacheKey]?.takeIf { !it.isRecycled }?.let { return@withContext it }
        }

        val rawBytes = runCatching {
            if (entry.size > MAX_ENTRY_BYTES) return@runCatching null
            zipFile.getInputStream(entry).use { it.readBytes() }
        }.getOrNull() ?: return@withContext null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null

        var sample = 1
        while (bounds.outWidth / sample > targetW * 1.4f) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts) ?: return@withContext null
        synchronized(pageCache) {
            pageCache[cacheKey] = bmp
        }
        bmp
    }

    suspend fun prefetchAround(index: Int, maxWidthPx: Int) = withContext(Dispatchers.IO) {
        for (delta in listOf(1, 2, -1)) {
            val target = index + delta
            if (target in 0 until pageCount) {
                runCatching { renderPage(target, maxWidthPx) }
            }
        }
    }

    override fun close() {
        synchronized(pageCache) { pageCache.clear() }
        runCatching { zipFile.close() }
    }

    companion object {
        private const val MAX_ENTRY_BYTES = 40L * 1024L * 1024L

        fun isImageEntryName(name: String): Boolean {
            val lower = name.lowercase()
            if (lower.startsWith("__macosx/") || lower.contains("/__macosx/")) return false
            val base = lower.substringAfterLast('/')
            if (base.isEmpty() || base.startsWith(".")) return false
            return base.endsWith(".jpg") || base.endsWith(".jpeg") || base.endsWith(".png") ||
                base.endsWith(".webp") || base.endsWith(".gif") || base.endsWith(".bmp")
        }

        fun scanImageEntries(zip: ZipFile): List<ZipEntry> {
            val list = mutableListOf<ZipEntry>()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (!e.isDirectory && isImageEntryName(e.name)) {
                    list.add(e)
                }
            }
            list.sortWith { a, b -> LocalLibraryManager.NaturalNameComparator.compare(a.name, b.name) }
            return list
        }

        fun extractFirstImageBytes(archiveFile: File): ByteArray? = runCatching {
            ZipFile(archiveFile).use { zip ->
                val first = scanImageEntries(zip).firstOrNull() ?: return@use null
                if (first.size > MAX_ENTRY_BYTES) return@use null
                zip.getInputStream(first).use { it.readBytes() }
            }
        }.getOrNull()

        fun countPages(archiveFile: File): Int = runCatching {
            ZipFile(archiveFile).use { zip -> scanImageEntries(zip).size }
        }.getOrDefault(0)
    }
}
