package com.myreader.feature.comic

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.util.LruCache
import com.myreader.core.memory.AppMemoryManager
import com.myreader.core.memory.MemoryTrimmable
import com.myreader.core.memory.SafeBitmapDecoder
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.ReaderArchive
import com.myreader.core.storage.ReaderDocument
import com.myreader.feature.pdf.PdfRenderEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Multi-format comic & manga archive engine:
 * - Zero-extraction CBZ / ZIP streaming via ReaderArchive
 * - Direct image folder reading with natural ordering
 * - Streaming Stored (uncompressed method 0x30 / 0) RAR4 / RAR5 (.cbr) parser via RandomAccessFile
 * - Memory-bounded LruCache + SafeBitmapDecoder + smart white-margin auto-crop
 */
class ComicArchiveEngine(private val archiveFile: File, document: ReaderDocument? = null) :
    Closeable, MemoryTrimmable {

    private sealed class PageSource {
        data class Zip(val entry: ZipEntry) : PageSource()
        data class FolderFile(val file: File) : PageSource()
        data class RarSlice(val name: String, val offset: Long, val size: Long) : PageSource()
    }

    private var zipFile: ReaderArchive? = null
    private var rarBytesFile: RandomAccessFile? = null
    private val sources: List<PageSource>
    @Volatile
    private var isClosed = false
    var unsupportedMessage: String? = null
        private set

    private val cacheBytes: Int = (Runtime.getRuntime().maxMemory() / 8L)
        .coerceIn(16L * 1024 * 1024, 48L * 1024 * 1024).toInt()

    private val pageCache = object : LruCache<String, Bitmap>(cacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    init {
        AppMemoryManager.register(this)
        if (document == null && archiveFile.isDirectory) {
            val imgs = scanDirectoryImages(archiveFile)
            sources = imgs.map { PageSource.FolderFile(it) }
        } else if (document == null) {
            val fmt = detectFormat(archiveFile)
            when (fmt) {
                "rar4", "rar5" -> {
                    val entries = runCatching {
                        if (fmt == "rar5") parseStoredRar5Entries(archiveFile) else parseStoredRar4Entries(archiveFile)
                    }.getOrDefault(emptyList())
                    if (entries.isEmpty()) {
                        unsupportedMessage = "该 CBR 使用了固实或压缩存储（非 Stored），暂不支持直接流式读取"
                        sources = emptyList()
                    } else {
                        rarBytesFile = runCatching { RandomAccessFile(archiveFile, "r") }.getOrNull()
                        sources = entries.sortedWith { a, b -> LocalLibraryManager.NaturalNameComparator.compare(a.name, b.name) }
                            .map { PageSource.RarSlice(it.name, it.offset, it.size) }
                    }
                }
                "7z" -> {
                    unsupportedMessage = "该 CB7 使用了 7z 压缩归档，请转为 CBZ 或解压为图片文件夹"
                    sources = emptyList()
                }
                else -> {
                    val zip = ReaderArchive.open(archiveFile, null)
                    zipFile = zip
                    sources = try {
                        scanImageEntries(zip.entries()).map { PageSource.Zip(it) }
                    } catch (e: Exception) {
                        zip.close()
                        AppMemoryManager.unregister(this)
                        throw e
                    }
                }
            }
        } else {
            val zip = ReaderArchive.open(archiveFile, document)
            zipFile = zip
            sources = try {
                scanImageEntries(zip.entries()).map { PageSource.Zip(it) }
            } catch (e: Exception) {
                zip.close()
                AppMemoryManager.unregister(this)
                throw e
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || level == 15) {
            pageCache.evictAll()
        } else {
            pageCache.trimToSize(cacheBytes / 2)
        }
    }

    val pageCount: Int get() = sources.size

    fun pageName(index: Int): String = when (val s = sources.getOrNull(index)) {
        is PageSource.Zip -> s.entry.name.substringAfterLast('/')
        is PageSource.FolderFile -> s.file.name
        is PageSource.RarSlice -> s.name.substringAfterLast('/')
        null -> ""
    }

    suspend fun renderPage(
        index: Int,
        maxWidthPx: Int,
        autoCropMargins: Boolean = false
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (isClosed) return@withContext null
        val source = sources.getOrNull(index) ?: return@withContext null
        val targetW = maxWidthPx.coerceIn(480, 2048)
        val cacheKey = "${index}_${targetW}_$autoCropMargins"
        pageCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        val decoded = when (source) {
            is PageSource.FolderFile -> {
                if (!source.file.isFile || source.file.length() !in 1..MAX_ENTRY_BYTES) {
                    null
                } else {
                    SafeBitmapDecoder.decodeFile(
                        path = source.file.absolutePath,
                        maxWidth = targetW,
                        maxHeight = MAX_PAGE_HEIGHT,
                        maxPixels = MAX_PAGE_PIXELS
                    )
                }
            }
            is PageSource.Zip, is PageSource.RarSlice -> {
                val rawBytes = readSourceBytes(source) ?: return@withContext null
                SafeBitmapDecoder.decodeByteArray(
                    bytes = rawBytes,
                    maxWidth = targetW,
                    maxHeight = MAX_PAGE_HEIGHT,
                    maxPixels = MAX_PAGE_PIXELS
                )
            }
        } ?: return@withContext null

        val finalBmp = if (autoCropMargins) cropWhiteMargins(decoded) else decoded
        if (!isClosed) {
            pageCache.put(cacheKey, finalBmp)
        }
        finalBmp
    }

    private fun readSourceBytes(source: PageSource): ByteArray? = runCatching {
        when (source) {
            is PageSource.FolderFile -> {
                if (!source.file.isFile || source.file.length() > MAX_ENTRY_BYTES) null else source.file.readBytes()
            }
            is PageSource.Zip -> {
                val zf = zipFile ?: return@runCatching null
                if (source.entry.size > MAX_ENTRY_BYTES) return@runCatching null
                zf.getInputStream(source.entry).use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > MAX_ENTRY_BYTES) return@runCatching null
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
            }
            is PageSource.RarSlice -> {
                val raf = rarBytesFile ?: return@runCatching null
                if (source.size <= 0 || source.size > MAX_ENTRY_BYTES) return@runCatching null
                synchronized(raf) {
                    val buf = ByteArray(source.size.toInt())
                    raf.seek(source.offset)
                    raf.readFully(buf)
                    buf
                }
            }
        }
    }.getOrNull()

    private fun cropWhiteMargins(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val bounds = PdfRenderEngine.findContentBounds(w, h, step = 6) { y, rowBuf ->
            source.getPixels(rowBuf, 0, w, 0, y, w, 1)
            rowBuf
        } ?: return source
        return runCatching {
            val cropped = Bitmap.createBitmap(source, bounds.left, bounds.top, bounds.width, bounds.height)
            if (cropped !== source) source.recycle()
            cropped
        }.getOrElse { source }
    }

    suspend fun prefetchAround(
        index: Int,
        maxWidthPx: Int,
        autoCropMargins: Boolean = false,
        paired: Boolean = false
    ) = withContext(Dispatchers.IO) {
        for (target in com.myreader.core.ui.adjacentPages(index, paired, pageCount)) {
            if (isClosed || AppMemoryManager.isHeapTight()) return@withContext
            try {
                renderPage(target, maxWidthPx, autoCropMargins)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // A broken neighbour must not interrupt reading the visible page.
            }
        }
    }

    override fun close() {
        isClosed = true
        AppMemoryManager.unregister(this)
        pageCache.evictAll()
        runCatching { zipFile?.close() }
        runCatching { rarBytesFile?.close() }
    }

    data class RarEntrySlice(val name: String, val offset: Long, val size: Long)

    companion object {
        private const val MAX_ENTRY_BYTES = 40L * 1024L * 1024L
        private const val MAX_RAR_HEADER_BYTES = 1024 * 1024
        private const val MAX_PAGE_HEIGHT = 3200
        private const val MAX_PAGE_PIXELS = 4_500_000

        fun detectFormat(file: File): String {
            if (file.isDirectory) return "dir"
            val head = ByteArray(16)
            val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
            if (n >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) return "zip"
            if (n >= 8 && head.copyOf(8).contentEquals(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00))) return "rar5"
            if (n >= 7 && head.copyOf(7).contentEquals(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00))) return "rar4"
            if (n >= 6 && head.copyOf(6).contentEquals(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C))) return "7z"
            return "zip"
        }

        fun scanDirectoryImages(dir: File): List<File> {
            if (!dir.isDirectory) return emptyList()
            return dir.walkTopDown()
                .filter { it.isFile && isImageEntryName(it.name) && it.length() in 1..MAX_ENTRY_BYTES }
                .sortedWith { a, b -> LocalLibraryManager.NaturalNameComparator.compare(a.name, b.name) }
                .toList()
        }

        fun parseStoredRar4Entries(file: File): List<RarEntrySlice> {
            if (!file.isFile) return emptyList()
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val fileLen = raf.length()
                    if (fileLen < 14L) return@use emptyList()
                    val out = mutableListOf<RarEntrySlice>()
                    var pos = 7L
                    val prefix = ByteArray(11)

                    fun u16(buf: ByteArray, o: Int) = (buf[o].toInt() and 0xFF) or ((buf[o + 1].toInt() and 0xFF) shl 8)
                    fun u32(buf: ByteArray, o: Int): Long = (buf[o].toLong() and 0xFF) or
                        ((buf[o + 1].toLong() and 0xFF) shl 8) or
                        ((buf[o + 2].toLong() and 0xFF) shl 16) or
                        ((buf[o + 3].toLong() and 0xFF) shl 24)

                    while (pos + 7L <= fileLen) {
                        raf.seek(pos)
                        val prefRead = minOf(11L, fileLen - pos).toInt()
                        raf.readFully(prefix, 0, prefRead)
                        val headType = prefix[2].toInt() and 0xFF
                        val headFlags = u16(prefix, 3)
                        val headSize = u16(prefix, 5)
                        if (headSize < 7 || headSize > MAX_RAR_HEADER_BYTES || pos + headSize > fileLen) break
                        if (headType == 0x7B) break

                        if (headType == 0x74) {
                            if (headSize < 32 || pos + headSize.toLong() > fileLen) break
                            val hdr = ByteArray(headSize)
                            raf.seek(pos)
                            raf.readFully(hdr)
                            var packSize = u32(hdr, 7)
                            var unpSize = u32(hdr, 11)
                            val method = hdr[25].toInt() and 0xFF
                            val nameSize = u16(hdr, 26)
                            var cursor = 32
                            if ((headFlags and 0x0100) != 0) {
                                if (cursor + 8 > headSize) break
                                val highPack = u32(hdr, cursor)
                                val highUnp = u32(hdr, cursor + 4)
                                if (highPack > 0x7FFF_FFFFL || highUnp > 0x7FFF_FFFFL) break
                                packSize = packSize or (highPack shl 32)
                                unpSize = unpSize or (highUnp shl 32)
                                cursor += 8
                            }
                            if (packSize < 0L || unpSize < 0L || cursor + nameSize > headSize) break
                            val rawName = hdr.copyOfRange(cursor, cursor + nameSize)
                            val nameBytes = if ((headFlags and 0x0200) != 0) {
                                val zeroIdx = rawName.indexOf(0.toByte())
                                if (zeroIdx >= 0) rawName.copyOf(zeroIdx) else rawName
                            } else rawName
                            val name = String(nameBytes, Charset.forName("UTF-8")).replace('\\', '/')
                            val dataStart = pos + headSize.toLong()
                            if (packSize > fileLen - dataStart) break
                            val dataEnd = dataStart + packSize
                            val isDir = (headFlags and 0xE0) == 0xE0
                            if (!isDir && method == 0x30 && (headFlags and 0x04) == 0 && packSize == unpSize && unpSize in 1..MAX_ENTRY_BYTES) {
                                if (isImageEntryName(name)) {
                                    out.add(RarEntrySlice(name, dataStart, unpSize))
                                }
                            }
                            pos = dataEnd
                            continue
                        }

                        val addSize = if ((headFlags and 0x8000) != 0 && prefRead >= 11) u32(prefix, 7) else 0L
                        val nextPos = pos + headSize.toLong() + addSize
                        if (nextPos <= pos || nextPos > fileLen) break
                        pos = nextPos
                    }
                    out
                }
            }.getOrDefault(emptyList())
        }

        fun parseStoredRar5Entries(file: File): List<RarEntrySlice> {
            if (!file.isFile) return emptyList()
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val fileLen = raf.length()
                    if (fileLen < 16L) return@use emptyList()
                    val out = mutableListOf<RarEntrySlice>()
                    var pos = 8L
                    val vintBuf = ByteArray(16)

                    while (pos + 6L <= fileLen) {
                        val sizeOffset = pos + 4L
                        val probeLen = minOf(vintBuf.size.toLong(), fileLen - sizeOffset).toInt()
                        if (probeLen <= 0) break
                        raf.seek(sizeOffset)
                        raf.readFully(vintBuf, 0, probeLen)

                        val (headSize, p1Rel) = readRarVint(vintBuf, 0, probeLen)
                        val headStart = sizeOffset + p1Rel.toLong()
                        val headEnd = headStart + headSize
                        if (headSize <= 0L || headSize > MAX_RAR_HEADER_BYTES || headEnd > fileLen) break

                        val hdr = ByteArray(headSize.toInt())
                        raf.seek(headStart)
                        raf.readFully(hdr)

                        val (headType, p2) = readRarVint(hdr, 0)
                        val (headFlags, p3) = readRarVint(hdr, p2)
                        if (headType < 0L || headFlags < 0L) break
                        var cur = p3
                        if ((headFlags and 0x01L) != 0L) {
                            val r = readRarVint(hdr, cur)
                            if (r.first < 0L) break
                            cur = r.second
                        }
                        val dataSize = if ((headFlags and 0x02L) != 0L) {
                            val r = readRarVint(hdr, cur)
                            if (r.first < 0L) break
                            cur = r.second
                            r.first
                        } else 0L
                        if (dataSize < 0L || dataSize > fileLen - headEnd) break
                        if (headType == 5L) break
                        if (headType == 2L) {
                            val (fileFlags, f1) = readRarVint(hdr, cur)
                            val (unpSize, f2) = readRarVint(hdr, f1)
                            val (_, f3) = readRarVint(hdr, f2) // attributes
                            var fc = f3
                            if ((fileFlags and 0x02L) != 0L && fc + 4 <= hdr.size) fc += 4
                            if ((fileFlags and 0x04L) != 0L && fc + 4 <= hdr.size) fc += 4
                            val (compInfo, c1) = readRarVint(hdr, fc)
                            val (_, c2) = readRarVint(hdr, c1) // host os
                            val (nameLen, c3) = readRarVint(hdr, c2)
                            val isDir = (fileFlags and 0x01L) != 0L
                            val method = ((compInfo shr 7) and 0x07L).toInt()
                            val nl = if (nameLen in 1L..hdr.size.toLong()) nameLen.toInt() else -1
                            if (nl > 0 && c3 + nl <= hdr.size) {
                                val name = String(hdr, c3, nl, Charset.forName("UTF-8")).replace('\\', '/')
                                if (!isDir && method == 0 && dataSize == unpSize && unpSize in 1..MAX_ENTRY_BYTES && isImageEntryName(name)) {
                                    out.add(RarEntrySlice(name, headEnd, unpSize))
                                }
                            }
                        }
                        val nextPos = headEnd + dataSize
                        if (nextPos <= pos) break
                        pos = nextPos
                    }
                    out
                }
            }.getOrDefault(emptyList())
        }

        fun parseStoredRar4Entries(data: ByteArray): List<RarEntrySlice> {
            if (data.size < 14) return emptyList()
            val out = mutableListOf<RarEntrySlice>()
            var pos = 7
            fun u16(o: Int) = (data[o].toInt() and 0xFF) or ((data[o + 1].toInt() and 0xFF) shl 8)
            fun u32(o: Int): Long = (data[o].toLong() and 0xFF) or
                ((data[o + 1].toLong() and 0xFF) shl 8) or
                ((data[o + 2].toLong() and 0xFF) shl 16) or
                ((data[o + 3].toLong() and 0xFF) shl 24)

            while (pos + 7 <= data.size) {
                val headType = data[pos + 2].toInt() and 0xFF
                val headFlags = u16(pos + 3)
                val headSize = u16(pos + 5)
                if (headSize < 7 || pos + headSize > data.size) break
                if (headType == 0x7B) break
                if (headType == 0x74) {
                    if (headSize < 32 || pos + headSize > data.size) break
                    var packSize = u32(pos + 7)
                    var unpSize = u32(pos + 11)
                    val method = data[pos + 25].toInt() and 0xFF
                    val nameSize = u16(pos + 26)
                    var cursor = pos + 32
                    if ((headFlags and 0x0100) != 0) {
                        if (cursor + 8 > pos + headSize) break
                        val highPack = u32(cursor)
                        val highUnp = u32(cursor + 4)
                        if (highPack > 0x7FFF_FFFFL || highUnp > 0x7FFF_FFFFL) break
                        packSize = packSize or (highPack shl 32)
                        unpSize = unpSize or (highUnp shl 32)
                        cursor += 8
                    }
                    if (packSize < 0L || unpSize < 0L || cursor + nameSize > pos + headSize) break
                    val rawName = data.copyOfRange(cursor, cursor + nameSize)
                    val nameBytes = if ((headFlags and 0x0200) != 0) {
                        val zeroIdx = rawName.indexOf(0.toByte())
                        if (zeroIdx >= 0) rawName.copyOf(zeroIdx) else rawName
                    } else rawName
                    val name = String(nameBytes, Charset.forName("UTF-8")).replace('\\', '/')
                    val dataStart = pos.toLong() + headSize.toLong()
                    val dataEnd = dataStart + packSize
                    if (dataEnd > data.size) break
                    val isDir = (headFlags and 0xE0) == 0xE0
                    if (!isDir && method == 0x30 && (headFlags and 0x04) == 0 && packSize == unpSize && unpSize in 1..MAX_ENTRY_BYTES) {
                        if (isImageEntryName(name)) {
                            out.add(RarEntrySlice(name, dataStart, unpSize))
                        }
                    }
                    pos = dataEnd.toInt()
                    continue
                }
                val addSize = if ((headFlags and 0x8000) != 0 && pos + 11 <= data.size) u32(pos + 7).toInt() else 0
                pos += headSize + addSize
            }
            return out
        }

        private fun readRarVint(buf: ByteArray, start: Int, limit: Int = buf.size): Pair<Long, Int> {
            var pos = start
            var v = 0L
            var shift = 0
            val maxEnd = minOf(limit, buf.size)
            while (pos < maxEnd && shift < 63) {
                val b = buf[pos++].toInt() and 0xFF
                v = v or ((b.toLong() and 0x7FL) shl shift)
                if ((b and 0x80) == 0) return v to pos
                shift += 7
            }
            return -1L to maxEnd
        }

        fun parseStoredRar5Entries(data: ByteArray): List<RarEntrySlice> {
            if (data.size < 16) return emptyList()
            val out = mutableListOf<RarEntrySlice>()
            var pos = 8
            while (pos + 6 <= data.size) {
                pos += 4 // CRC32
                val (headSize, p1) = readRarVint(data, pos)
                val headEnd = p1 + headSize.toInt()
                if (headSize <= 0 || headEnd > data.size) break
                val (headType, p2) = readRarVint(data, p1)
                val (headFlags, p3) = readRarVint(data, p2)
                if (headType < 0L || headFlags < 0L) break
                var cur = p3
                if ((headFlags and 0x01L) != 0L) {
                    val r = readRarVint(data, cur)
                    if (r.first < 0L) break
                    cur = r.second
                }
                val dataSize = if ((headFlags and 0x02L) != 0L) {
                    val r = readRarVint(data, cur)
                    if (r.first < 0L) break
                    cur = r.second
                    r.first
                } else 0L
                if (dataSize < 0L || dataSize > data.size - headEnd) break
                if (headType == 5L) break
                if (headType == 2L) {
                    val (fileFlags, f1) = readRarVint(data, cur)
                    val (unpSize, f2) = readRarVint(data, f1)
                    val (_, f3) = readRarVint(data, f2) // attributes
                    var fc = f3
                    if ((fileFlags and 0x02L) != 0L && fc + 4 <= headEnd) fc += 4
                    if ((fileFlags and 0x04L) != 0L && fc + 4 <= headEnd) fc += 4
                    val (compInfo, c1) = readRarVint(data, fc)
                    val (_, c2) = readRarVint(data, c1) // host os
                    val (nameLen, c3) = readRarVint(data, c2)
                    val isDir = (fileFlags and 0x01L) != 0L
                    val method = ((compInfo shr 7) and 0x07L).toInt()
                    val nl = if (nameLen in 1L..headEnd.toLong()) nameLen.toInt() else -1
                    if (nl > 0 && c3 + nl <= headEnd) {
                        val name = String(data, c3, nl, Charset.forName("UTF-8")).replace('\\', '/')
                        if (!isDir && method == 0 && dataSize == unpSize && unpSize in 1..MAX_ENTRY_BYTES && isImageEntryName(name)) {
                            out.add(RarEntrySlice(name, headEnd.toLong(), unpSize))
                        }
                    }
                }
                val nextPos = headEnd.toLong() + dataSize
                if (nextPos <= pos || nextPos > data.size) break
                pos = nextPos.toInt()
            }
            return out
        }

        fun isImageEntryName(name: String): Boolean {
            val lower = name.lowercase()
            if (lower.startsWith("__macosx/") || lower.contains("/__macosx/")) return false
            val base = lower.substringAfterLast('/')
            if (base.isEmpty() || base.startsWith(".")) return false
            return base.endsWith(".jpg") || base.endsWith(".jpeg") || base.endsWith(".png") ||
                base.endsWith(".webp") || base.endsWith(".gif") || base.endsWith(".bmp")
        }

        fun scanImageEntries(zip: ZipFile): List<ZipEntry> = scanImageEntries(zip.entries())

        private fun scanImageEntries(entries: java.util.Enumeration<out ZipEntry>): List<ZipEntry> {
            val list = mutableListOf<ZipEntry>()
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
            if (archiveFile.isDirectory) {
                return@runCatching scanDirectoryImages(archiveFile).firstOrNull()
                    ?.takeIf { it.length() in 1..MAX_ENTRY_BYTES }
                    ?.readBytes()
            }
            val fmt = detectFormat(archiveFile)
            if (fmt == "rar4" || fmt == "rar5") {
                val list = (if (fmt == "rar5") parseStoredRar5Entries(archiveFile) else parseStoredRar4Entries(archiveFile))
                    .sortedWith { a, b -> LocalLibraryManager.NaturalNameComparator.compare(a.name, b.name) }
                val first = list.firstOrNull() ?: return@runCatching null
                if (first.size !in 1..MAX_ENTRY_BYTES) return@runCatching null
                return@runCatching RandomAccessFile(archiveFile, "r").use { raf ->
                    val buf = ByteArray(first.size.toInt())
                    raf.seek(first.offset)
                    raf.readFully(buf)
                    buf
                }
            }
            ZipFile(archiveFile).use { zip ->
                val first = scanImageEntries(zip).firstOrNull() ?: return@use null
                if (first.size > MAX_ENTRY_BYTES) return@use null
                zip.getInputStream(first).use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > MAX_ENTRY_BYTES) return@use null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }
        }.getOrNull()

        fun countPages(archiveFile: File): Int = runCatching {
            if (archiveFile.isDirectory) return@runCatching scanDirectoryImages(archiveFile).size
            val fmt = detectFormat(archiveFile)
            if (fmt == "rar4" || fmt == "rar5") {
                return@runCatching (if (fmt == "rar5") parseStoredRar5Entries(archiveFile) else parseStoredRar4Entries(archiveFile)).size
            }
            ZipFile(archiveFile).use { zip -> scanImageEntries(zip).size }
        }.getOrDefault(0)
    }
}
