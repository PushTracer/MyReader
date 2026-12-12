package com.myreader.feature.pdf

import android.os.ParcelFileDescriptor
import com.myreader.core.storage.ReaderDocument
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.zip.Inflater
import kotlin.math.min

data class PdfOutlineNode(
    val title: String,
    val pageIndex: Int,
    val depth: Int
)

data class PdfSearchHit(
    val pageIndex: Int,
    val snippet: String
)

data class PdfDocumentStructure(
    val outlines: List<PdfOutlineNode>,
    val pageTexts: List<String>
)

object PdfSpreadLogic {
    fun stepForNext(currentPage: Int, totalPages: Int, coverAlone: Boolean): Int {
        if (totalPages <= 1) return 1
        if (coverAlone && currentPage == 0) return 1
        return if (currentPage + 1 < totalPages) 2 else 1
    }

    fun prevPage(currentPage: Int, coverAlone: Boolean): Int {
        if (currentPage <= 0) return 0
        if (coverAlone && currentPage == 1) return 0
        return (currentPage - 2).coerceAtLeast(if (coverAlone) 1 else 0)
    }

    fun hasSecondPage(currentPage: Int, totalPages: Int, coverAlone: Boolean): Boolean {
        if (coverAlone && currentPage == 0) return false
        return currentPage + 1 < totalPages
    }
}

/**
 * Streaming PDF structure, text & decryption engine:
 * - Scans PDF objects in bounded 64KB buffers without loading the whole file into heap or String.
 * - Uses O(1) seek over binary streams when direct `/Length N` is valid, avoiding reading large image/font payloads.
 * - Extracts Outlines (/Outlines -> multi-level TOC) and Page Texts (/Contents + /ToUnicode CMap) in a single index pass.
 * - Streams Standard Security Handler RC4 (R=2/3/4) decryption directly to output file.
 */
object PdfStructureEngine {

    private const val IO_BUFFER_SIZE = 64 * 1024
    private const val HEAD_TAIL_PROBE_BYTES = 32 * 1024
    private const val DECRYPT_PROBE_BYTES = 64 * 1024
    private const val MAX_DICT_BYTES = 64 * 1024
    private const val MAX_OBJECTS = 200_000
    private const val MAX_CMAP_STREAM_BYTES = 1024 * 1024
    private const val MAX_CONTENT_STREAM_BYTES = 2 * 1024 * 1024
    private const val MAX_INFLATE_BYTES = 4 * 1024 * 1024
    private const val MAX_PAGE_TEXT_CHARS = 128_000
    private const val MAX_TOTAL_TEXT_CHARS = 4_000_000
    private const val CANCEL_CHECK_INTERVAL = 128

    private val STD_PADDING = byteArrayOf(
        0x28, 0xBF.toByte(), 0x4E, 0x5E, 0x4E, 0x75, 0x8A.toByte(), 0x41,
        0x64, 0x00, 0x4E, 0x56, 0xFF.toByte(), 0xFA.toByte(), 0x01, 0x08,
        0x2E, 0x2E, 0x00, 0xB6.toByte(), 0xD0.toByte(), 0x68, 0x3E, 0x80.toByte(),
        0x2F, 0x0C, 0xA9.toByte(), 0xFE.toByte(), 0x64, 0x53, 0x69, 0x7A
    )

    private val STREAM_BYTES = "stream".toByteArray(Charsets.US_ASCII)
    private val ENDSTREAM_BYTES = "endstream".toByteArray(Charsets.US_ASCII)
    private val ENDOBJ_BYTES = "endobj".toByteArray(Charsets.US_ASCII)

    private val TRAILER_ENCRYPT_REGEX = Regex("""/Encrypt\s+(\d+)\s+(\d+)\s+R""")
    private val TRAILER_ID_REGEX = Regex("""/ID\s*\[\s*<([0-9A-Fa-f]+)>""")
    private val TRAILER_ROOT_REGEX = Regex("""/Root\s+(\d+)\s+\d+\s+R""")
    private val CATALOG_REGEX = Regex("""/Type\s*/Catalog\b""")
    private val DIRECT_LENGTH_REGEX = Regex("""/Length\s+(\d+)(?!\s+\d+\s+R)\b""")
    private val OUTLINES_REF_REGEX = Regex("""/Outlines\s+(\d+)\s+\d+\s+R""")
    private val FIRST_REF_REGEX = Regex("""/First\s+(\d+)\s+\d+\s+R""")
    private val NEXT_REF_REGEX = Regex("""/Next\s+(\d+)\s+\d+\s+R""")
    private val PAGES_REF_REGEX = Regex("""/Pages\s+(\d+)\s+\d+\s+R""")
    private val KIDS_REGEX = Regex("""(?s)/Kids\s*\[(.*?)]""")
    private val OBJ_REF_REGEX = Regex("""(\d+)\s+\d+\s+R""")
    private val TYPE_PAGE_REGEX = Regex("""/Type\s*/Page(?![a-zA-Z])""")
    private val TYPE_PAGES_REGEX = Regex("""/Type\s*/Pages\b""")
    private val DEST_REF_REGEX = Regex("""/Dest\s*\[\s*(\d+)\s+\d+\s+R""")
    private val ACTION_REF_REGEX = Regex("""/A\s+(\d+)\s+\d+\s+R""")
    private val D_REF_REGEX = Regex("""/D\s*\[\s*(\d+)\s+\d+\s+R""")
    private val TITLE_LITERAL_REGEX = Regex("""/Title\s*\(([^)\\]*(?:\\.[^)\\]*)*)\)""")
    private val TITLE_HEX_REGEX = Regex("""/Title\s*<([0-9A-Fa-f\s]+)>""")
    private val CONTENTS_SINGLE_REGEX = Regex("""/Contents\s+(\d+)\s+\d+\s+R""")
    private val CONTENTS_ARRAY_REGEX = Regex("""(?s)/Contents\s*\[(.*?)]""")
    private val FONT_DICT_REF_REGEX = Regex("""/Font\s+(\d+)\s+\d+\s+R""")
    private val FONT_INLINE_REGEX = Regex("""(?s)/Font\s*<<(.*?)>>""")
    private val FONT_ENTRY_REGEX = Regex("""/([A-Za-z0-9_+.\-]+)\s+(\d+)\s+\d+\s+R""")
    private val TO_UNICODE_REF_REGEX = Regex("""/ToUnicode\s+(\d+)\s+\d+\s+R""")
    private val BFCHAR_SEC_REGEX = Regex("""(?s)beginbfchar(.*?)endbfchar""")
    private val BFCHAR_PAIR_REGEX = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
    private val BFRANGE_SEC_REGEX = Regex("""(?s)beginbfrange(.*?)endbfrange""")
    private val BFRANGE_LINE_REGEX = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
    private val TF_REGEX = Regex("""/([A-Za-z0-9_+.\-]+)\s+[\d.]+\s+Tf""")
    private val OP_REGEX = Regex(
        """(?s)/([A-Za-z0-9_+.\-]+)\s+[\d.]+\s+Tf|(\((?:\\.|[^\\()])*\)|<[0-9A-Fa-f\s]+>)\s*(?:Tj|'|")|\[((?:[^\[\]]|\((?:\\.|[^\\()])*\))*)]\s*TJ|\bT\*|\bTd\b|\bTD\b"""
    )
    private val ARRAY_TOK_REGEX = Regex("""\((?:\\.|[^\\()])*\)|<[0-9A-Fa-f\s]+>|-?\d+(?:\.\d+)?""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t]{2,}""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val LIT_REGEX = Regex("""\(([^)\\]*(?:\\.[^)\\]*)*)\)""")
    private val ENC_V_REGEX = Regex("""/V\s+(\d+)""")
    private val ENC_R_REGEX = Regex("""/R\s+(\d+)""")
    private val ENC_LENGTH_REGEX = Regex("""/Length\s+(\d+)""")
    private val ENC_P_REGEX = Regex("""/P\s+(-?\d+)""")

    internal interface PdfByteSource : Closeable {
        val length: Long
        fun readAt(offset: Long, buffer: ByteArray, destOffset: Int = 0, count: Int = buffer.size - destOffset): Int
    }

    private class ByteArrayPdfSource(private val bytes: ByteArray) : PdfByteSource {
        override val length: Long get() = bytes.size.toLong()

        override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, count: Int): Int {
            if (offset < 0 || offset >= bytes.size || count <= 0) return -1
            val start = offset.toInt()
            val toCopy = min(count, bytes.size - start)
            System.arraycopy(bytes, start, buffer, destOffset, toCopy)
            return toCopy
        }

        override fun close() = Unit
    }

    private class RandomAccessPdfSource(private val raf: RandomAccessFile) : PdfByteSource {
        override val length: Long = raf.length()

        override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, count: Int): Int {
            if (offset < 0 || offset >= length || count <= 0) return -1
            synchronized(raf) {
                raf.seek(offset)
                return raf.read(buffer, destOffset, count)
            }
        }

        override fun close() {
            runCatching { raf.close() }
        }
    }

    private class FileChannelPdfSource(
        private val pfd: ParcelFileDescriptor,
        private val fis: FileInputStream,
        private val channel: FileChannel
    ) : PdfByteSource {
        override val length: Long = channel.size()

        override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, count: Int): Int {
            if (offset < 0 || offset >= length || count <= 0) return -1
            val toRead = min(count.toLong(), length - offset).toInt()
            if (toRead <= 0) return -1
            val bb = ByteBuffer.wrap(buffer, destOffset, toRead)
            var total = 0
            while (bb.hasRemaining()) {
                val n = channel.read(bb, offset + total)
                if (n <= 0) break
                total += n
            }
            return if (total > 0) total else -1
        }

        override fun close() {
            runCatching { channel.close() }
            runCatching { fis.close() }
            runCatching { pfd.close() }
        }
    }

    private fun openPdfSource(file: File?, document: ReaderDocument?): PdfByteSource? {
        if (document != null) {
            var pfd: ParcelFileDescriptor? = null
            var fis: FileInputStream? = null
            var channel: FileChannel? = null
            try {
                pfd = document.openDescriptor()
                fis = FileInputStream(pfd.fileDescriptor)
                channel = fis.channel
                val size = channel.size()
                if (size >= 0L) {
                    return FileChannelPdfSource(pfd, fis, channel)
                }
            } catch (_: Exception) {
                // Fall through and clean up partially opened descriptors
            }
            runCatching { channel?.close() }
            runCatching { fis?.close() }
            runCatching { pfd?.close() }
        }
        if (file != null && file.isFile) {
            return runCatching { RandomAccessPdfSource(RandomAccessFile(file, "r")) }.getOrNull()
        }
        return null
    }

    private data class StreamSlice(
        val dataOffset: Long,
        val dataLength: Long,
        val dict: String
    )

    private class PdfIndex(
        val dictByObj: LinkedHashMap<Int, String>,
        val streamByObj: HashMap<Int, StreamSlice>
    )

    private class BufferedPdfCursor(private val source: PdfByteSource) {
        private val buf = ByteArray(IO_BUFFER_SIZE)
        private var bufStartOffset = 0L
        private var bufLimit = 0
        private var hitEof = false
        var position = 0L
            private set

        val totalLength: Long get() = source.length

        fun hasRemaining(): Boolean = !hitEof && position < totalLength

        fun seek(newPos: Long) {
            val clamped = newPos.coerceIn(0L, totalLength)
            position = clamped
            if (clamped < totalLength) hitEof = false
            if (clamped < bufStartOffset || clamped >= bufStartOffset + bufLimit) {
                bufStartOffset = clamped
                bufLimit = 0
            }
        }

        fun peekByte(delta: Int = 0): Int {
            val target = position + delta
            if (target < 0L || target >= totalLength) return -1
            if (target < bufStartOffset || target >= bufStartOffset + bufLimit) {
                refillAt(target)
            }
            val idx = (target - bufStartOffset).toInt()
            return if (idx in 0 until bufLimit) buf[idx].toInt() and 0xFF else -1
        }

        fun readByte(): Int {
            if (position >= totalLength) return -1
            if (position < bufStartOffset || position >= bufStartOffset + bufLimit) {
                refillAt(position)
            }
            val idx = (position - bufStartOffset).toInt()
            if (idx !in 0 until bufLimit) return -1
            position++
            return buf[idx].toInt() and 0xFF
        }

        fun matchAsciiAt(offset: Long, token: ByteArray): Boolean {
            if (offset < 0L || offset + token.size > totalLength) return false
            for (i in token.indices) {
                val target = offset + i
                if (target < bufStartOffset || target >= bufStartOffset + bufLimit) {
                    refillAt(target)
                }
                val idx = (target - bufStartOffset).toInt()
                if (idx !in 0 until bufLimit || buf[idx] != token[i]) {
                    return false
                }
            }
            return true
        }

        private fun refillAt(offset: Long) {
            val read = source.readAt(offset, buf, 0, buf.size)
            bufStartOffset = offset
            if (read > 0) {
                bufLimit = read
                hitEof = false
            } else {
                bufLimit = 0
                hitEof = true
            }
        }
    }

    fun isEncryptedPdf(bytes: ByteArray): Boolean {
        return isEncryptedPdf(ByteArrayPdfSource(bytes))
    }

    fun isEncryptedPdf(file: File?, document: ReaderDocument? = null): Boolean {
        val source = openPdfSource(file, document) ?: return false
        return source.use { isEncryptedPdf(it) }
    }

    private fun isEncryptedPdf(source: PdfByteSource): Boolean {
        val len = source.length
        if (len <= 0L) return false
        val tailStart = (len - HEAD_TAIL_PROBE_BYTES).coerceAtLeast(0L)
        val tail = readAsciiRange(source, tailStart, (len - tailStart).toInt())
        if (TRAILER_ENCRYPT_REGEX.containsMatchIn(tail)) return true
        val head = readAsciiRange(source, 0L, min(len, HEAD_TAIL_PROBE_BYTES.toLong()).toInt())
        return TRAILER_ENCRYPT_REGEX.containsMatchIn(head)
    }

    fun extractOutlines(bytes: ByteArray): List<PdfOutlineNode> {
        return extractOutlines(ByteArrayPdfSource(bytes))
    }

    fun extractOutlines(file: File, document: ReaderDocument? = null): List<PdfOutlineNode> {
        val source = openPdfSource(file, document) ?: return emptyList()
        return source.use { extractOutlines(it) }
    }

    private fun extractOutlines(source: PdfByteSource): List<PdfOutlineNode> {
        val index = indexPdfObjects(source)
        return extractOutlinesFromIndex(index.dictByObj)
    }

    fun extractPageTexts(bytes: ByteArray): List<String> {
        return extractPageTexts(ByteArrayPdfSource(bytes))
    }

    fun extractPageTexts(file: File, document: ReaderDocument? = null): List<String> {
        val source = openPdfSource(file, document) ?: return emptyList()
        return source.use { extractPageTexts(it) }
    }

    private fun extractPageTexts(source: PdfByteSource): List<String> {
        val index = indexPdfObjects(source)
        return extractPageTextsFromIndex(index, source)
    }

    fun extractStructure(
        file: File?,
        document: ReaderDocument? = null,
        cancelCheck: () -> Unit = {}
    ): PdfDocumentStructure {
        val source = openPdfSource(file, document) ?: return PdfDocumentStructure(emptyList(), emptyList())
        return source.use {
            val index = indexPdfObjects(it, cancelCheck)
            val outlines = extractOutlinesFromIndex(index.dictByObj)
            val pageTexts = extractPageTextsFromIndex(index, it, cancelCheck)
            PdfDocumentStructure(outlines = outlines, pageTexts = pageTexts)
        }
    }

    fun extractStructure(bytes: ByteArray, cancelCheck: () -> Unit = {}): PdfDocumentStructure {
        ByteArrayPdfSource(bytes).use { source ->
            val index = indexPdfObjects(source, cancelCheck)
            val outlines = extractOutlinesFromIndex(index.dictByObj)
            val pageTexts = extractPageTextsFromIndex(index, source, cancelCheck)
            return PdfDocumentStructure(outlines = outlines, pageTexts = pageTexts)
        }
    }

    /**
     * Decrypt Standard Security Handler RC4 (R=2/3/4) PDF to an unencrypted copy for native PdfRenderer.
     * Returns false when password is incorrect or cipher is unsupported (e.g. AESV3).
     */
    fun decryptStandardPdf(bytes: ByteArray, password: String, outputFile: File): Boolean {
        return decryptStandardPdf(ByteArrayPdfSource(bytes), password, outputFile)
    }

    fun decryptStandardPdf(
        file: File?,
        document: ReaderDocument?,
        password: String,
        outputFile: File,
        cancelCheck: () -> Unit = {}
    ): Boolean {
        val source = openPdfSource(file, document) ?: return false
        return source.use { decryptStandardPdf(it, password, outputFile, cancelCheck) }
    }

    private fun decryptStandardPdf(
        source: PdfByteSource,
        password: String,
        outputFile: File,
        cancelCheck: () -> Unit = {}
    ): Boolean {
        try {
            val len = source.length
            if (len <= 0L) return false
            val tailStart = (len - DECRYPT_PROBE_BYTES).coerceAtLeast(0L)
            val tailText = readAsciiRange(source, tailStart, (len - tailStart).toInt())
            val headText = readAsciiRange(source, 0L, min(len, DECRYPT_PROBE_BYTES.toLong()).toInt())

            val encRef = (TRAILER_ENCRYPT_REGEX.findAll(tailText).lastOrNull()
                ?: TRAILER_ENCRYPT_REGEX.findAll(headText).lastOrNull())?.let {
                it.groupValues[1].toIntOrNull() to it.groupValues[2].toIntOrNull()
            } ?: return false

            val index = indexPdfObjects(source, cancelCheck)
            val objects = index.dictByObj
            val encBody = objects[encRef.first] ?: return false
            if (encBody.contains("/AESV3") || encBody.contains("/AESV2")) return false

            val v = ENC_V_REGEX.find(encBody)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val r = ENC_R_REGEX.find(encBody)?.groupValues?.get(1)?.toIntOrNull() ?: 2
            if (r > 4 || v > 4) return false

            val lengthBits = ENC_LENGTH_REGEX.find(encBody)?.groupValues?.get(1)?.toIntOrNull() ?: 40
            val keyLen = if (r == 2) 5 else (lengthBits / 8).coerceIn(5, 16)
            val pInt = ENC_P_REGEX.find(encBody)?.groupValues?.get(1)?.toLongOrNull()?.toInt() ?: -4
            val oBytes = extractPdfStringBytes(encBody, "O") ?: return false
            val uBytes = extractPdfStringBytes(encBody, "U") ?: return false
            val idHex = (TRAILER_ID_REGEX.findAll(tailText).lastOrNull()
                ?: TRAILER_ID_REGEX.findAll(headText).lastOrNull())?.groupValues?.get(1).orEmpty()
            val idBytes = hexToBytes(idHex)

            val fileKey = deriveUserKey(password.toByteArray(Charsets.ISO_8859_1), oBytes, pInt, idBytes, r, keyLen)
            val ok = verifyUserKey(fileKey, uBytes, idBytes, r)
            if (!ok) return false

            val catalogObjNum = objects.entries.firstOrNull { CATALOG_REGEX.containsMatchIn(it.value) }?.key
                ?: TRAILER_ROOT_REGEX.findAll(tailText).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                ?: TRAILER_ROOT_REGEX.findAll(headText).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                ?: 1

            val offsets = linkedMapOf<Int, Long>()
            val ioBuf = ByteArray(IO_BUFFER_SIZE)
            var bytesSinceCheck = 0L

            CountingOutputStream(BufferedOutputStream(FileOutputStream(outputFile), IO_BUFFER_SIZE)).use { out ->
                out.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))

                for ((objNum, dictBody) in objects.toSortedMap()) {
                    cancelCheck()
                    if (objNum == encRef.first) continue
                    offsets[objNum] = out.bytesWritten
                    val objKey = computeObjectKey(fileKey, objNum, 0)
                    val slice = index.streamByObj[objNum]
                    out.write("$objNum 0 obj\n".toByteArray(Charsets.US_ASCII))
                    if (slice == null) {
                        val decryptedDict = decryptDictStrings(dictBody, objKey)
                        out.write(decryptedDict.toByteArray(Charsets.ISO_8859_1))
                        out.write("\nendobj\n".toByteArray(Charsets.US_ASCII))
                    } else {
                        val decryptedDict = decryptDictStrings(slice.dict, objKey)
                        out.write(decryptedDict.toByteArray(Charsets.ISO_8859_1))
                        out.write("stream\n".toByteArray(Charsets.US_ASCII))
                        val cipher = Rc4Cipher(objKey)
                        var remaining = slice.dataLength
                        var readPos = slice.dataOffset
                        while (remaining > 0L) {
                            val chunk = min(remaining, ioBuf.size.toLong()).toInt()
                            val n = source.readAt(readPos, ioBuf, 0, chunk)
                            if (n <= 0) {
                                return false
                            }
                            cipher.processInPlace(ioBuf, 0, n)
                            out.write(ioBuf, 0, n)
                            readPos += n
                            remaining -= n
                            bytesSinceCheck += n
                            if (bytesSinceCheck >= 512 * 1024) {
                                cancelCheck()
                                bytesSinceCheck = 0L
                            }
                        }
                        out.write("\nendstream\nendobj\n".toByteArray(Charsets.US_ASCII))
                    }
                }

                val xrefStart = out.bytesWritten
                val maxObj = offsets.keys.maxOrNull() ?: 0
                out.write("xref\n0 ${maxObj + 1}\n".toByteArray(Charsets.US_ASCII))
                out.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
                for (i in 1..maxObj) {
                    val off = offsets[i]
                    if (off != null) {
                        out.write(String.format(java.util.Locale.ROOT, "%010d 00000 n \n", off).toByteArray(Charsets.US_ASCII))
                    } else {
                        out.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
                    }
                }
                out.write("trailer\n<< /Size ${maxObj + 1} /Root $catalogObjNum 0 R >>\nstartxref\n$xrefStart\n%%EOF\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }
            return true
        } catch (t: Throwable) {
            runCatching { outputFile.delete() }
            if (t is RuntimeException || t is Error) throw t
            return false
        }
    }

    fun searchPages(pageTexts: List<String>, query: String, maxHits: Int = 80): List<PdfSearchHit> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val hits = mutableListOf<PdfSearchHit>()
        for ((idx, text) in pageTexts.withIndex()) {
            if (text.isEmpty()) continue
            val pos = text.indexOf(needle, ignoreCase = true)
            if (pos >= 0) {
                val start = (pos - 24).coerceAtLeast(0)
                val end = (pos + needle.length + 48).coerceAtMost(text.length)
                val snippet = text.substring(start, end).replace('\n', ' ').trim()
                hits.add(PdfSearchHit(pageIndex = idx, snippet = snippet))
                if (hits.size >= maxHits) break
            }
        }
        return hits
    }

    private fun readAsciiRange(source: PdfByteSource, offset: Long, length: Int): String {
        if (length <= 0 || offset >= source.length) return ""
        val buf = ByteArray(length)
        var total = 0
        while (total < length) {
            val n = source.readAt(offset + total, buf, total, length - total)
            if (n <= 0) break
            total += n
        }
        return if (total > 0) String(buf, 0, total, Charsets.ISO_8859_1) else ""
    }

    private fun indexPdfObjects(source: PdfByteSource, cancelCheck: () -> Unit = {}): PdfIndex {
        val dictByObj = LinkedHashMap<Int, String>()
        val streamByObj = HashMap<Int, StreamSlice>()
        val cursor = BufferedPdfCursor(source)
        var objCount = 0
        var lastCancelCheckPos = 0L

        while (cursor.hasRemaining() && dictByObj.size < MAX_OBJECTS) {
            if (cursor.position - lastCancelCheckPos >= 512 * 1024) {
                cancelCheck()
                lastCancelCheckPos = cursor.position
            }

            // Object declarations start at beginning of file or after whitespace/newline
            val firstByte = cursor.peekByte(0)
            if (firstByte !in '0'.code..'9'.code) {
                cursor.readByte()
                continue
            }
            val atTokenBoundary = cursor.position == 0L || run {
                val prev = cursor.peekByte(-1)
                prev == '\n'.code || prev == '\r'.code || prev == ' '.code || prev == '\t'.code
            }
            if (!atTokenBoundary) {
                cursor.readByte()
                continue
            }

            val objHeader = tryParseObjHeader(cursor)
            if (objHeader == null) {
                cursor.readByte()
                continue
            }

            val objId = objHeader
            objCount++
            if (objCount % CANCEL_CHECK_INTERVAL == 0) {
                cancelCheck()
            }

            // Read object dictionary/body until `stream` or `endobj`, never buffering stream payloads
            val dictOut = ByteArrayOutputStream(256)
            var parenDepth = 0
            var escaped = false
            var foundStream = false
            var foundEndObj = false

            while (cursor.hasRemaining()) {
                val b = cursor.peekByte(0)
                if (b < 0) break

                if (parenDepth > 0) {
                    cursor.readByte()
                    if (dictOut.size() < MAX_DICT_BYTES) dictOut.write(b)
                    if (escaped) {
                        escaped = false
                    } else if (b == '\\'.code) {
                        escaped = true
                    } else if (b == '('.code) {
                        parenDepth++
                    } else if (b == ')'.code) {
                        parenDepth--
                    }
                    continue
                }

                if (b == '('.code) {
                    cursor.readByte()
                    if (dictOut.size() < MAX_DICT_BYTES) dictOut.write(b)
                    parenDepth = 1
                    escaped = false
                    continue
                }

                if (b == 's'.code && isPrecededByPdfBoundary(cursor) && cursor.matchAsciiAt(cursor.position, STREAM_BYTES)) {
                    val afterStreamPos = cursor.position + STREAM_BYTES.size
                    val next1 = peekAt(cursor, afterStreamPos)
                    if (next1 == '\r'.code || next1 == '\n'.code) {
                        foundStream = true
                        break
                    }
                }

                if (b == 'e'.code && isPrecededByPdfBoundary(cursor) && cursor.matchAsciiAt(cursor.position, ENDOBJ_BYTES)) {
                    val afterEndObj = peekAt(cursor, cursor.position + ENDOBJ_BYTES.size)
                    if (afterEndObj == -1 || isPdfDelimiterOrWhitespace(afterEndObj)) {
                        cursor.seek(cursor.position + ENDOBJ_BYTES.size)
                        foundEndObj = true
                        break
                    }
                }

                cursor.readByte()
                if (dictOut.size() < MAX_DICT_BYTES) {
                    dictOut.write(b)
                }
            }

            val dictStr = String(dictOut.toByteArray(), Charsets.ISO_8859_1)
            dictByObj[objId] = dictStr

            if (foundStream) {
                cursor.seek(cursor.position + STREAM_BYTES.size)
                val eol1 = cursor.readByte()
                if (eol1 == '\r'.code && cursor.peekByte(0) == '\n'.code) {
                    cursor.readByte()
                }
                val dataOffset = cursor.position

                var dataLength = -1L
                var jumpedViaDirectLength = false
                val directLen = DIRECT_LENGTH_REGEX.find(dictStr)?.groupValues?.get(1)?.toLongOrNull()
                if (directLen != null && directLen >= 0L && dataOffset + directLen <= cursor.totalLength) {
                    val probePos = dataOffset + directLen
                    cursor.seek(probePos)
                    var skipped = 0
                    while (skipped < 8) {
                        val ch = cursor.peekByte(0)
                        if (ch == '\r'.code || ch == '\n'.code || ch == ' '.code || ch == '\t'.code) {
                            cursor.readByte()
                            skipped++
                        } else {
                            break
                        }
                    }
                    if (cursor.matchAsciiAt(cursor.position, ENDSTREAM_BYTES)) {
                        dataLength = directLen
                        cursor.seek(cursor.position + ENDSTREAM_BYTES.size)
                        jumpedViaDirectLength = true
                    }
                }

                if (!jumpedViaDirectLength) {
                    cursor.seek(dataOffset)
                    val endstreamOffset = scanForEndstreamOffset(cursor, cancelCheck)
                    if (endstreamOffset >= dataOffset) {
                        var trimmedEnd = endstreamOffset
                        // Trim single trailing CR, LF, or CRLF immediately preceding endstream
                        if (trimmedEnd > dataOffset && peekByteFromSource(source, trimmedEnd - 1) == '\n'.code) {
                            trimmedEnd--
                            if (trimmedEnd > dataOffset && peekByteFromSource(source, trimmedEnd - 1) == '\r'.code) {
                                trimmedEnd--
                            }
                        } else if (trimmedEnd > dataOffset && peekByteFromSource(source, trimmedEnd - 1) == '\r'.code) {
                            trimmedEnd--
                        }
                        dataLength = (trimmedEnd - dataOffset).coerceAtLeast(0L)
                        cursor.seek(endstreamOffset + ENDSTREAM_BYTES.size)
                    } else {
                        dataLength = 0L
                    }
                }

                streamByObj[objId] = StreamSlice(
                    dataOffset = dataOffset,
                    dataLength = dataLength.coerceAtLeast(0L),
                    dict = dictStr
                )

                // Advance past trailing `endobj` (bounded scan up to 2KB)
                var steps = 0
                while (cursor.hasRemaining() && steps < 2048) {
                    if (cursor.peekByte(0) == 'e'.code && cursor.matchAsciiAt(cursor.position, ENDOBJ_BYTES)) {
                        cursor.seek(cursor.position + ENDOBJ_BYTES.size)
                        break
                    }
                    cursor.readByte()
                    steps++
                }
            } else if (!foundEndObj) {
                // Reached EOF without closing endobj
                break
            }
        }

        return PdfIndex(dictByObj = dictByObj, streamByObj = streamByObj)
    }

    private fun tryParseObjHeader(cursor: BufferedPdfCursor): Int? {
        val start = cursor.position
        while (cursor.hasRemaining()) {
            val ch = cursor.peekByte(0)
            if (ch == ' '.code || ch == '\t'.code) {
                cursor.readByte()
            } else {
                break
            }
        }
        val objNum = readUnsignedInt(cursor)
        if (objNum == null) {
            cursor.seek(start)
            return null
        }
        if (!consumePdfWhitespace(cursor)) {
            cursor.seek(start)
            return null
        }
        val genNum = readUnsignedInt(cursor)
        if (genNum == null) {
            cursor.seek(start)
            return null
        }
        if (!consumePdfWhitespace(cursor)) {
            cursor.seek(start)
            return null
        }
        if (!cursor.matchAsciiAt(cursor.position, "obj".toByteArray(Charsets.US_ASCII))) {
            cursor.seek(start)
            return null
        }
        val afterObj = peekAt(cursor, cursor.position + 3)
        if (afterObj != -1 && !isPdfDelimiterOrWhitespace(afterObj)) {
            cursor.seek(start)
            return null
        }
        cursor.seek(cursor.position + 3)
        return objNum
    }

    private fun readUnsignedInt(cursor: BufferedPdfCursor): Int? {
        var value = 0L
        var digits = 0
        while (cursor.hasRemaining() && digits < 10) {
            val ch = cursor.peekByte(0)
            if (ch in '0'.code..'9'.code) {
                cursor.readByte()
                value = value * 10L + (ch - '0'.code)
                digits++
            } else {
                break
            }
        }
        if (digits == 0 || value > Int.MAX_VALUE) return null
        return value.toInt()
    }

    private fun consumePdfWhitespace(cursor: BufferedPdfCursor): Boolean {
        var count = 0
        while (cursor.hasRemaining()) {
            val ch = cursor.peekByte(0)
            if (ch == ' '.code || ch == '\t'.code || ch == '\r'.code || ch == '\n'.code) {
                cursor.readByte()
                count++
            } else {
                break
            }
        }
        return count > 0
    }

    private fun isPrecededByPdfBoundary(cursor: BufferedPdfCursor): Boolean {
        val prev = cursor.peekByte(-1)
        return prev == -1 || isPdfDelimiterOrWhitespace(prev)
    }

    private fun isPdfDelimiterOrWhitespace(b: Int): Boolean {
        return b <= 32 || b == '<'.code || b == '>'.code || b == '['.code || b == ']'.code ||
            b == '('.code || b == ')'.code || b == '/'.code || b == '%'.code
    }

    private fun peekAt(cursor: BufferedPdfCursor, targetPos: Long): Int {
        val saved = cursor.position
        cursor.seek(targetPos)
        val b = cursor.peekByte(0)
        cursor.seek(saved)
        return b
    }

    private fun peekByteFromSource(source: PdfByteSource, offset: Long): Int {
        val one = ByteArray(1)
        return if (source.readAt(offset, one, 0, 1) == 1) one[0].toInt() and 0xFF else -1
    }

    private fun scanForEndstreamOffset(cursor: BufferedPdfCursor, cancelCheck: () -> Unit): Long {
        var lastCancelCheck = cursor.position
        while (cursor.hasRemaining()) {
            val pos = cursor.position
            if (pos - lastCancelCheck >= 512 * 1024) {
                cancelCheck()
                lastCancelCheck = pos
            }
            val b = cursor.readByte()
            if (b < 0) break
            if (b == 'e'.code && cursor.matchAsciiAt(pos, ENDSTREAM_BYTES)) {
                val afterPos = pos + ENDSTREAM_BYTES.size
                val after = peekAt(cursor, afterPos)
                if (after == -1 || isPdfDelimiterOrWhitespace(after)) {
                    var probe = afterPos
                    var wsSteps = 0
                    while (wsSteps < 32 && probe < cursor.totalLength) {
                        val ch = peekAt(cursor, probe)
                        if (ch == ' '.code || ch == '\t'.code || ch == '\r'.code || ch == '\n'.code) {
                            probe++
                            wsSteps++
                        } else {
                            break
                        }
                    }
                    if (probe >= cursor.totalLength || cursor.matchAsciiAt(probe, ENDOBJ_BYTES)) {
                        return pos
                    }
                }
            }
        }
        return -1L
    }

    private fun extractOutlinesFromIndex(objects: Map<Int, String>): List<PdfOutlineNode> {
        if (objects.isEmpty()) return emptyList()
        val pageIndexByObj = buildPageObjectMap(objects)
        val catalog = objects.values.firstOrNull { CATALOG_REGEX.containsMatchIn(it) } ?: return emptyList()
        val outlinesRef = OUTLINES_REF_REGEX.find(catalog)?.groupValues?.get(1)?.toIntOrNull()
            ?: return emptyList()
        val rootBody = objects[outlinesRef] ?: return emptyList()
        val firstRef = FIRST_REF_REGEX.find(rootBody)?.groupValues?.get(1)?.toIntOrNull()
            ?: return emptyList()

        val result = mutableListOf<PdfOutlineNode>()
        val visited = HashSet<Int>()

        fun walk(objId: Int?, depth: Int) {
            var cur = objId
            while (cur != null && visited.add(cur) && result.size < 400) {
                val body = objects[cur] ?: break
                val title = extractPdfTitle(body)
                val destPage = resolveOutlineDestPage(body, objects, pageIndexByObj)
                if (title.isNotBlank() && destPage >= 0) {
                    result.add(PdfOutlineNode(title = title, pageIndex = destPage, depth = depth))
                }
                val childFirst = FIRST_REF_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()
                if (childFirst != null && depth < 6) {
                    walk(childFirst, depth + 1)
                }
                cur = NEXT_REF_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()
            }
        }
        walk(firstRef, 0)
        return result
    }

    private fun extractPageTextsFromIndex(
        index: PdfIndex,
        source: PdfByteSource,
        cancelCheck: () -> Unit = {}
    ): List<String> {
        val objects = index.dictByObj
        if (objects.isEmpty()) return emptyList()
        val orderedPages = orderedPageObjects(objects)
        if (orderedPages.isEmpty()) return emptyList()

        val cmapCache = HashMap<Int, Map<Int, String>>()
        var totalChars = 0

        return orderedPages.map { pageObjId ->
            cancelCheck()
            if (totalChars >= MAX_TOTAL_TEXT_CHARS) {
                return@map ""
            }
            val pageBody = objects[pageObjId].orEmpty()
            val cmaps = collectFontCMaps(pageBody, index, source, cmapCache)
            val contentIds = extractContentStreamRefs(pageBody)
            val pageText = buildString {
                for (cid in contentIds) {
                    if (length >= MAX_PAGE_TEXT_CHARS) break
                    val slice = index.streamByObj[cid] ?: continue
                    if (isBinaryMediaStream(slice.dict)) continue
                    if (slice.dataLength <= 0L || slice.dataLength > MAX_CONTENT_STREAM_BYTES) continue
                    val rawStream = readStreamSlice(source, slice, MAX_CONTENT_STREAM_BYTES) ?: continue
                    val decoded = if (slice.dict.contains("/FlateDecode")) {
                        inflateQuiet(rawStream, MAX_INFLATE_BYTES)
                    } else {
                        rawStream
                    }
                    if (decoded.isNotEmpty()) {
                        val extracted = extractTextOperators(decoded, cmaps)
                        if (extracted.isNotEmpty()) {
                            if (isNotEmpty()) append('\n')
                            val remainingCap = MAX_PAGE_TEXT_CHARS - length
                            if (extracted.length > remainingCap) {
                                append(extracted, 0, remainingCap)
                            } else {
                                append(extracted)
                            }
                        }
                    }
                }
            }.trim()
            totalChars += pageText.length
            pageText
        }
    }

    private fun isBinaryMediaStream(dict: String): Boolean {
        return dict.contains("/Subtype /Image") ||
            dict.contains("/Subtype/Image") ||
            dict.contains("/DCTDecode") ||
            dict.contains("/JPXDecode") ||
            dict.contains("/JBIG2Decode") ||
            dict.contains("/CCITTFaxDecode") ||
            dict.contains("/Length1")
    }

    private fun readStreamSlice(source: PdfByteSource, slice: StreamSlice, maxBytes: Int): ByteArray? {
        if (slice.dataLength <= 0L || slice.dataLength > maxBytes.toLong()) return null
        val len = slice.dataLength.toInt()
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = source.readAt(slice.dataOffset + offset, buf, offset, len - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == len) buf else buf.copyOf(offset)
    }

    private fun orderedPageObjects(objects: Map<Int, String>): List<Int> {
        val catalog = objects.values.firstOrNull { CATALOG_REGEX.containsMatchIn(it) } ?: return emptyList()
        val rootPages = PAGES_REF_REGEX.find(catalog)?.groupValues?.get(1)?.toIntOrNull()
            ?: return emptyList()
        val result = mutableListOf<Int>()
        val visited = HashSet<Int>()

        fun walkPages(nodeId: Int) {
            if (!visited.add(nodeId) || result.size > 20000) return
            val body = objects[nodeId] ?: return
            val kidsMatch = KIDS_REGEX.find(body)
            if (kidsMatch != null && !body.contains("/Type /Page\n") && !body.contains("/Type/Page") && !TYPE_PAGE_REGEX.containsMatchIn(body)) {
                for (ref in OBJ_REF_REGEX.findAll(kidsMatch.groupValues[1])) {
                    val childId = ref.groupValues[1].toIntOrNull() ?: continue
                    walkPages(childId)
                }
            } else if (kidsMatch != null && TYPE_PAGES_REGEX.containsMatchIn(body)) {
                for (ref in OBJ_REF_REGEX.findAll(kidsMatch.groupValues[1])) {
                    val childId = ref.groupValues[1].toIntOrNull() ?: continue
                    walkPages(childId)
                }
            } else {
                result.add(nodeId)
            }
        }
        walkPages(rootPages)
        return result
    }

    private fun buildPageObjectMap(objects: Map<Int, String>): Map<Int, Int> {
        val map = HashMap<Int, Int>()
        orderedPageObjects(objects).forEachIndexed { idx, objId -> map[objId] = idx }
        return map
    }

    private fun resolveOutlineDestPage(
        body: String,
        objects: Map<Int, String>,
        pageIndexByObj: Map<Int, Int>
    ): Int {
        val directRef = DEST_REF_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()
        if (directRef != null) return pageIndexByObj[directRef] ?: -1

        val actionRef = ACTION_REF_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()
        val actionBody = actionRef?.let { objects[it] } ?: body
        val dRef = D_REF_REGEX.find(actionBody)?.groupValues?.get(1)?.toIntOrNull()
        if (dRef != null) return pageIndexByObj[dRef] ?: -1
        return -1
    }

    private fun extractPdfTitle(body: String): String {
        val literal = TITLE_LITERAL_REGEX.find(body)?.groupValues?.get(1)
        if (literal != null) {
            val raw = unescapePdfLiteral(literal)
            return decodePdfStringBytes(raw)
        }
        val hex = TITLE_HEX_REGEX.find(body)?.groupValues?.get(1)
        if (hex != null) {
            return decodePdfStringBytes(hexToBytes(hex))
        }
        return ""
    }

    private fun extractContentStreamRefs(pageBody: String): List<Int> {
        val single = CONTENTS_SINGLE_REGEX.find(pageBody)?.groupValues?.get(1)?.toIntOrNull()
        if (single != null) return listOf(single)
        val arr = CONTENTS_ARRAY_REGEX.find(pageBody)?.groupValues?.get(1) ?: return emptyList()
        return OBJ_REF_REGEX.findAll(arr).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
    }

    private fun collectFontCMaps(
        pageBody: String,
        index: PdfIndex,
        source: PdfByteSource,
        cmapCache: MutableMap<Int, Map<Int, String>>
    ): Map<String, Map<Int, String>> {
        val objects = index.dictByObj
        val fontMaps = HashMap<String, Map<Int, String>>()
        val fontDictRef = FONT_DICT_REF_REGEX.find(pageBody)?.groupValues?.get(1)?.toIntOrNull()
        val fontSection = fontDictRef?.let { objects[it] }
            ?: FONT_INLINE_REGEX.find(pageBody)?.groupValues?.get(1)
            ?: return fontMaps
        for (m in FONT_ENTRY_REGEX.findAll(fontSection)) {
            val fontName = m.groupValues[1]
            val fontObj = objects[m.groupValues[2].toIntOrNull()] ?: continue
            val toUniRef = TO_UNICODE_REF_REGEX.find(fontObj)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val cached = cmapCache[toUniRef]
            if (cached != null) {
                if (cached.isNotEmpty()) fontMaps[fontName] = cached
                continue
            }
            val uniSlice = index.streamByObj[toUniRef]
            if (uniSlice == null || uniSlice.dataLength <= 0L || uniSlice.dataLength > MAX_CMAP_STREAM_BYTES) {
                cmapCache[toUniRef] = emptyMap()
                continue
            }
            val raw = readStreamSlice(source, uniSlice, MAX_CMAP_STREAM_BYTES)
            if (raw == null) {
                cmapCache[toUniRef] = emptyMap()
                continue
            }
            val cmapBytes = if (uniSlice.dict.contains("/FlateDecode")) inflateQuiet(raw, MAX_CMAP_STREAM_BYTES) else raw
            val cmap = parseToUnicodeCMap(String(cmapBytes, Charsets.ISO_8859_1))
            cmapCache[toUniRef] = cmap
            if (cmap.isNotEmpty()) fontMaps[fontName] = cmap
        }
        return fontMaps
    }

    private fun parseToUnicodeCMap(cmapText: String): Map<Int, String> {
        val map = HashMap<Int, String>()
        for (sec in BFCHAR_SEC_REGEX.findAll(cmapText)) {
            for (pair in BFCHAR_PAIR_REGEX.findAll(sec.groupValues[1])) {
                val src = pair.groupValues[1].toIntOrNull(16) ?: continue
                val dst = String(hexToBytes(pair.groupValues[2]), Charsets.UTF_16BE)
                map[src] = dst
            }
        }
        for (sec in BFRANGE_SEC_REGEX.findAll(cmapText)) {
            for (line in BFRANGE_LINE_REGEX.findAll(sec.groupValues[1])) {
                val start = line.groupValues[1].toIntOrNull(16) ?: continue
                val end = line.groupValues[2].toIntOrNull(16) ?: continue
                val targetStart = line.groupValues[3].toIntOrNull(16) ?: continue
                val span = (end - start).coerceIn(0, 512)
                for (i in 0..span) {
                    map[start + i] = String(Character.toChars(targetStart + i))
                }
            }
        }
        return map
    }

    private fun extractTextOperators(stream: ByteArray, cmaps: Map<String, Map<Int, String>>): String {
        val text = String(stream, Charsets.ISO_8859_1)
        val out = StringBuilder()
        var currentFont: String? = null

        for (m in OP_REGEX.findAll(text)) {
            val whole = m.value
            val fontName = m.groupValues[1]
            if (fontName.isNotEmpty() && TF_REGEX.matches(whole)) {
                currentFont = fontName
                continue
            }
            if (whole == "T*" || whole == "Td" || whole == "TD") {
                if (out.isNotEmpty() && !out.endsWith('\n') && !out.endsWith(' ')) out.append(' ')
                continue
            }
            val singleToken = m.groupValues[2]
            if (singleToken.isNotEmpty()) {
                out.append(decodeOperand(singleToken, currentFont?.let { cmaps[it] }))
                continue
            }
            val arrayBody = m.groupValues[3]
            if (arrayBody.isNotEmpty()) {
                for (tok in ARRAY_TOK_REGEX.findAll(arrayBody)) {
                    val v = tok.value
                    if (v.startsWith("(") || v.startsWith("<")) {
                        out.append(decodeOperand(v, currentFont?.let { cmaps[it] }))
                    } else {
                        val kern = v.toDoubleOrNull() ?: 0.0
                        if (kern < -180 && out.isNotEmpty() && !out.endsWith(' ')) out.append(' ')
                    }
                }
                if (out.isNotEmpty() && !out.endsWith('\n')) out.append('\n')
            }
        }
        return out.toString().replace(MULTI_SPACE_REGEX, " ").trim()
    }

    private fun decodeOperand(token: String, cmap: Map<Int, String>?): String {
        val rawBytes = if (token.startsWith("(") && token.endsWith(")")) {
            unescapePdfLiteral(token.substring(1, token.length - 1))
        } else if (token.startsWith("<") && token.endsWith(">")) {
            hexToBytes(token.substring(1, token.length - 1))
        } else {
            return ""
        }
        if (cmap != null && cmap.isNotEmpty()) {
            // Try 2-byte big-endian codes first when even length matches keys > 255
            val twoByte = rawBytes.size >= 2 && rawBytes.size % 2 == 0 && (
                cmap.keys.any { it > 0xFF } ||
                    (cmap.containsKey(((rawBytes[0].toInt() and 0xFF) shl 8) or (rawBytes[1].toInt() and 0xFF)))
                )
            val sb = StringBuilder()
            if (twoByte) {
                var i = 0
                while (i + 1 < rawBytes.size) {
                    val code = ((rawBytes[i].toInt() and 0xFF) shl 8) or (rawBytes[i + 1].toInt() and 0xFF)
                    sb.append(cmap[code] ?: "")
                    i += 2
                }
                if (sb.isNotEmpty()) return sb.toString()
            }
            for (b in rawBytes) {
                val code = b.toInt() and 0xFF
                sb.append(cmap[code] ?: (code.toChar().toString()))
            }
            return sb.toString()
        }
        return decodePdfStringBytes(rawBytes)
    }

    private fun inflateQuiet(data: ByteArray, maxOutputBytes: Int = MAX_INFLATE_BYTES): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(min(data.size * 2, maxOutputBytes).coerceAtLeast(64))
            val buf = ByteArray(8192)
            while (!inflater.finished() && out.size() < maxOutputBytes) {
                val n = inflater.inflate(buf)
                if (n <= 0) break
                val writeCount = min(n, maxOutputBytes - out.size())
                out.write(buf, 0, writeCount)
            }
            out.toByteArray()
        } catch (_: Exception) {
            ByteArray(0)
        } finally {
            inflater.end()
        }
    }

    private fun unescapePdfLiteral(raw: String): ByteArray {
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                val next = raw[++i]
                when (next) {
                    'n' -> out.write('\n'.code)
                    'r' -> out.write('\r'.code)
                    't' -> out.write('\t'.code)
                    'b' -> out.write('\b'.code)
                    'f' -> out.write(0x0C)
                    '(', ')', '\\' -> out.write(next.code)
                    in '0'..'7' -> {
                        var oct = next.code - '0'.code
                        repeat(2) {
                            if (i + 1 < raw.length && raw[i + 1] in '0'..'7') {
                                oct = oct * 8 + (raw[++i].code - '0'.code)
                            }
                        }
                        out.write(oct and 0xFF)
                    }
                    '\r' -> if (i + 1 < raw.length && raw[i + 1] == '\n') i++
                    '\n' -> {}
                    else -> out.write(next.code and 0xFF)
                }
            } else {
                out.write(c.code and 0xFF)
            }
            i++
        }
        return out.toByteArray()
    }

    private fun decodePdfStringBytes(raw: ByteArray): String {
        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16BE)
        }
        if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16LE)
        }
        return String(raw, Charsets.UTF_8).let { utf ->
            if (utf.contains('\uFFFD')) String(raw, Charset.forName("GBK")) else utf
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(WHITESPACE_REGEX, "")
        val padded = if (clean.length % 2 == 1) "${clean}0" else clean
        return ByteArray(padded.length / 2) { i ->
            padded.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
        }
    }

    private fun extractPdfStringBytes(body: String, key: String): ByteArray? {
        val lit = Regex("""/$key\s*\(([^)\\]*(?:\\.[^)\\]*)*)\)""").find(body)?.groupValues?.get(1)
        if (lit != null) return unescapePdfLiteral(lit)
        val hex = Regex("""/$key\s*<([0-9A-Fa-f\s]+)>""").find(body)?.groupValues?.get(1)
        if (hex != null) return hexToBytes(hex)
        return null
    }

    private fun deriveUserKey(
        password: ByteArray,
        oEntry: ByteArray,
        pInt: Int,
        idBytes: ByteArray,
        revision: Int,
        keyLen: Int
    ): ByteArray {
        val padded = ByteArray(32)
        val copyLen = min(password.size, 32)
        System.arraycopy(password, 0, padded, 0, copyLen)
        if (copyLen < 32) System.arraycopy(STD_PADDING, 0, padded, copyLen, 32 - copyLen)

        val md5 = MessageDigest.getInstance("MD5")
        md5.update(padded)
        md5.update(oEntry.copyOf(32))
        md5.update(
            byteArrayOf(
                (pInt and 0xFF).toByte(),
                ((pInt ushr 8) and 0xFF).toByte(),
                ((pInt ushr 16) and 0xFF).toByte(),
                ((pInt ushr 24) and 0xFF).toByte()
            )
        )
        md5.update(idBytes)
        var digest = md5.digest()
        if (revision >= 3) {
            repeat(50) {
                md5.reset()
                md5.update(digest, 0, keyLen)
                digest = md5.digest()
            }
        }
        return digest.copyOf(keyLen)
    }

    private fun verifyUserKey(fileKey: ByteArray, uEntry: ByteArray, idBytes: ByteArray, revision: Int): Boolean {
        return if (revision == 2) {
            val check = rc4(fileKey, STD_PADDING)
            check.contentEquals(uEntry.copyOf(32))
        } else {
            val md5 = MessageDigest.getInstance("MD5")
            md5.update(STD_PADDING)
            md5.update(idBytes)
            var enc = rc4(fileKey, md5.digest())
            for (i in 1..19) {
                val k = ByteArray(fileKey.size) { idx -> (fileKey[idx].toInt() xor i).toByte() }
                enc = rc4(k, enc)
            }
            uEntry.size >= 16 && enc.copyOf(16).contentEquals(uEntry.copyOf(16))
        }
    }

    private fun computeObjectKey(fileKey: ByteArray, objNum: Int, genNum: Int): ByteArray {
        val md5 = MessageDigest.getInstance("MD5")
        md5.update(fileKey)
        md5.update(
            byteArrayOf(
                (objNum and 0xFF).toByte(),
                ((objNum ushr 8) and 0xFF).toByte(),
                ((objNum ushr 16) and 0xFF).toByte(),
                (genNum and 0xFF).toByte(),
                ((genNum ushr 8) and 0xFF).toByte()
            )
        )
        val outLen = min(fileKey.size + 5, 16)
        return md5.digest().copyOf(outLen)
    }

    private fun decryptDictStrings(dict: String, objKey: ByteArray): String {
        return LIT_REGEX.replace(dict) { m ->
            val plain = rc4(objKey, unescapePdfLiteral(m.groupValues[1]))
            "<" + plain.joinToString("") { "%02X".format(it) } + ">"
        }
    }

    private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val out = data.copyOf()
        Rc4Cipher(key).processInPlace(out, 0, out.size)
        return out
    }

    private class Rc4Cipher(key: ByteArray) {
        private val s = IntArray(256) { it }
        private var a = 0
        private var b = 0

        init {
            var j = 0
            for (i in 0 until 256) {
                j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
                val tmp = s[i]; s[i] = s[j]; s[j] = tmp
            }
        }

        fun processInPlace(buffer: ByteArray, offset: Int, length: Int) {
            val end = offset + length
            for (k in offset until end) {
                a = (a + 1) and 0xFF
                b = (b + s[a]) and 0xFF
                val tmp = s[a]; s[a] = s[b]; s[b] = tmp
                buffer[k] = (buffer[k].toInt() xor s[(s[a] + s[b]) and 0xFF]).toByte()
            }
        }
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.close()
        }
    }
}
