package com.myreader.feature.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile

data class BookChapterRef(
    val index: Int,
    val title: String,
    val startByteOffset: Long = 0L,
    val endByteOffset: Long = 0L,
    val epubEntryName: String? = null
)

data class TextSearchHit(
    val chapterIndex: Int,
    val chapterTitle: String,
    val snippet: String
)

data class PurificationRule(
    val pattern: String,
    val replacement: String = "",
    val isRegex: Boolean = false
)

/**
 * High-performance TXT & EPUB book engine:
 * - Auto-detects UTF-8 vs GB18030/GBK encoding for Chinese novels.
 * - Indexes 50MB+ TXT files by byte offset without loading the entire file into RAM.
 * - Parses EPUB 2/3 container -> OPF spine -> clean chapter text.
 */
class TextBookEngine(private val file: File, private val isEpub: Boolean) {

    var detectedCharset: Charset = Charsets.UTF_8
        private set

    var chapters: List<BookChapterRef> = emptyList()
        private set

    private val chapterRegex = Regex(
        """^\s*(第[零一二三四五六七八九十百千万两0-9]{1,8}[章节回卷集部篇节][^\n]{0,40}|Chapter\s+\d+[^\n]{0,40}|序章[^\n]{0,30}|楔子[^\n]{0,30}|尾声[^\n]{0,30}|番外[^\n]{0,30})\s*$""",
        RegexOption.IGNORE_CASE
    )

    suspend fun openAndIndex(overrideCharset: Charset? = null): List<BookChapterRef> = withContext(Dispatchers.IO) {
        chapters = if (isEpub) indexEpub() else indexTxt(overrideCharset)
        chapters
    }

    suspend fun loadChapterContent(
        chapterIndex: Int,
        purifyRules: List<PurificationRule> = emptyList()
    ): String = withContext(Dispatchers.IO) {
        val ref = chapters.getOrNull(chapterIndex) ?: return@withContext ""
        val raw = if (isEpub && ref.epubEntryName != null) {
            readEpubChapter(ref.epubEntryName)
        } else {
            readTxtSlice(ref.startByteOffset, ref.endByteOffset)
        }
        applyPurification(raw, purifyRules)
    }

    suspend fun searchText(query: String, maxHits: Int = 50): List<TextSearchHit> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val hits = mutableListOf<TextSearchHit>()
        for (chap in chapters) {
            if (hits.size >= maxHits) break
            val content = loadChapterContent(chap.index)
            val pos = content.indexOf(query, ignoreCase = true)
            if (pos >= 0) {
                val start = (pos - 22).coerceAtLeast(0)
                val end = (pos + query.length + 38).coerceAtMost(content.length)
                val snippet = content.substring(start, end).replace('\n', ' ')
                hits.add(TextSearchHit(chap.index, chap.title, "…$snippet…"))
            }
        }
        hits
    }

    private fun indexTxt(overrideCharset: Charset? = null): List<BookChapterRef> {
        if (!file.exists() || file.length() == 0L) {
            return listOf(BookChapterRef(0, "正文", 0L, 0L))
        }
        detectedCharset = overrideCharset ?: detectCharset(file)
        val totalLen = file.length()
        val found = mutableListOf<Pair<String, Long>>()

        // Stream line-by-line tracking exact byte positions
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(64 * 1024)
            var fileOffset = 0L
            val lineBytes = java.io.ByteArrayOutputStream(256)
            var lineStartOffset = 0L

            while (true) {
                val read = raf.read(buf)
                if (read <= 0) break
                for (i in 0 until read) {
                    val b = buf[i]
                    if (b == '\n'.code.toByte()) {
                        if (lineBytes.size() in 2..140) {
                            val lineStr = lineBytes.toByteArray().toString(detectedCharset).trim()
                            if (chapterRegex.matches(lineStr)) {
                                found.add(lineStr to lineStartOffset)
                            }
                        }
                        lineBytes.reset()
                        lineStartOffset = fileOffset + i + 1
                    } else if (lineBytes.size() < 200) {
                        lineBytes.write(b.toInt())
                    }
                }
                fileOffset += read
            }
        }

        if (found.isEmpty()) {
            // Slice cleanly on newline boundaries (~28KB each) so multi-byte characters are NEVER split!
            val chunkSize = 28 * 1024L
            val refs = mutableListOf<BookChapterRef>()
            RandomAccessFile(file, "r").use { raf ->
                var pos = 0L
                var idx = 0
                while (pos < totalLen) {
                    var end = (pos + chunkSize).coerceAtMost(totalLen)
                    if (end < totalLen) {
                        raf.seek(end)
                        var scanned = 0
                        while (scanned < 2048 && end < totalLen) {
                            val ch = raf.read()
                            if (ch < 0) break
                            end++
                            scanned++
                            if (ch == '\n'.code) break
                        }
                    }
                    refs.add(BookChapterRef(idx, "第 ${idx + 1} 节", pos, end))
                    pos = end
                    idx++
                }
            }
            return refs
        }

        val result = mutableListOf<BookChapterRef>()
        if (found.first().second > 128L) {
            result.add(BookChapterRef(0, "序言 / 前言", 0L, found.first().second))
        }
        for (i in found.indices) {
            val start = found[i].second
            val end = if (i + 1 < found.size) found[i + 1].second else totalLen
            result.add(BookChapterRef(result.size, found[i].first, start, end))
        }
        return result
    }

    private fun readTxtSlice(startOffset: Long, endOffset: Long): String {
        val len = (endOffset - startOffset).coerceIn(0L, 2L * 1024 * 1024).toInt()
        if (len <= 0) return ""
        val bytes = ByteArray(len)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(startOffset)
            raf.readFully(bytes)
        }
        return bytes.toString(detectedCharset)
            .replace("\uFEFF", "")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
    }

    private fun indexEpub(): List<BookChapterRef> {
        return runCatching {
            ZipFile(file).use { zip ->
                val containerEntry = zip.getEntry("META-INF/container.xml")
                val opfPath = if (containerEntry != null) {
                    val xml = zip.getInputStream(containerEntry).bufferedReader().use { it.readText() }
                    val doc = Jsoup.parse(xml, "", org.jsoup.parser.Parser.xmlParser())
                    doc.selectFirst("rootfile")?.attr("full-path")
                } else null

                val opfEntry = opfPath?.let { zip.getEntry(it) }
                    ?: zip.entries().asSequence().firstOrNull { it.name.endsWith(".opf", ignoreCase = true) }

                if (opfEntry != null) {
                    val baseDir = opfEntry.name.substringBeforeLast('/', "")
                    val opfXml = zip.getInputStream(opfEntry).bufferedReader().use { it.readText() }
                    val doc = Jsoup.parse(opfXml, "", org.jsoup.parser.Parser.xmlParser())

                    val manifest = mutableMapOf<String, String>()
                    doc.select("manifest > item").forEach { item ->
                        manifest[item.attr("id")] = item.attr("href")
                    }

                    val spineHrefs = doc.select("spine > itemref").mapNotNull { ref ->
                        manifest[ref.attr("idref")]
                    }

                    if (spineHrefs.isNotEmpty()) {
                        return@use spineHrefs.mapIndexed { idx, href ->
                            val fullEntry = if (baseDir.isBlank()) href else "$baseDir/$href"
                            val cleanEntry = fullEntry.substringBefore('#')
                            val title = extractHtmlTitle(zip, cleanEntry) ?: "第 ${idx + 1} 章"
                            BookChapterRef(idx, title, epubEntryName = cleanEntry)
                        }
                    }
                }

                // Fallback: collect all xhtml/html entries in alphabetical order
                zip.entries().asSequence()
                    .filter { !it.isDirectory && (it.name.endsWith(".xhtml") || it.name.endsWith(".html") || it.name.endsWith(".htm")) }
                    .sortedBy { it.name }
                    .mapIndexed { idx, entry ->
                        val title = extractHtmlTitle(zip, entry.name) ?: "第 ${idx + 1} 章"
                        BookChapterRef(idx, title, epubEntryName = entry.name)
                    }.toList()
            }
        }.getOrElse { emptyList() }.ifEmpty {
            listOf(BookChapterRef(0, "EPUB 正文"))
        }
    }

    private fun extractHtmlTitle(zip: ZipFile, entryName: String): String? {
        val entry = zip.getEntry(entryName) ?: return null
        val html = zip.getInputStream(entry).bufferedReader().use { it.readText() }
        val doc = Jsoup.parse(html)
        val heading = doc.selectFirst("h1, h2, h3, title")?.text()?.trim()
        return heading?.takeIf { it.isNotBlank() && it.length <= 60 }
    }

    private fun readEpubChapter(entryName: String): String {
        return runCatching {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry(entryName) ?: return@use ""
                val html = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                val doc = Jsoup.parse(html)
                doc.select("script, style").remove()
                val paragraphs = doc.select("p, h1, h2, h3, h4, div")
                    .filter { it.ownText().isNotBlank() }
                    .map { it.text().trim() }
                if (paragraphs.isNotEmpty()) {
                    paragraphs.joinToString("\n\n")
                } else {
                    doc.body()?.text().orEmpty()
                }
            }
        }.getOrDefault("")
    }

    private fun applyPurification(text: String, rules: List<PurificationRule>): String {
        var out = text
        for (rule in rules) {
            if (rule.pattern.isBlank()) continue
            out = if (rule.isRegex) {
                runCatching { out.replace(Regex(rule.pattern), rule.replacement) }.getOrDefault(out)
            } else {
                out.replace(rule.pattern, rule.replacement)
            }
        }
        return out
    }

    companion object {
        val SupportedManualCharsets: List<Pair<String, Charset?>> = listOf(
            "自动识别" to null,
            "UTF-8" to Charsets.UTF_8,
            "GB18030 / GBK" to (runCatching { Charset.forName("GB18030") }.getOrNull() ?: Charsets.UTF_8),
            "Big5" to (runCatching { Charset.forName("Big5") }.getOrNull() ?: Charsets.UTF_8),
            "UTF-16LE" to Charsets.UTF_16LE
        )

        /**
         * Robust charset detector for Chinese & English novels:
         * 1. Checks UTF-8 / UTF-16 BOM headers and UTF-16 null-byte cadence.
         * 2. Trims trailing truncated multi-byte UTF-8 sequences at the sample buffer boundary
         *    (prevents 16KB slices from splitting a 3-byte Chinese character and mis-failing UTF-8!).
         * 3. Validates strict UTF-8 on the trimmed slice, and falls back to statistical CJK scoring
         *    across UTF-8, GB18030, and Big5 to handle even slightly dirty scraped TXT files.
         */
        fun detectCharset(file: File): Charset {
            val sampleLen = minOf(file.length(), 32 * 1024L).toInt()
            if (sampleLen <= 0) return Charsets.UTF_8
            val sample = ByteArray(sampleLen)
            RandomAccessFile(file, "r").use { it.readFully(sample) }

            // 1. Explicit BOM detection
            if (sample.size >= 3 &&
                sample[0] == 0xEF.toByte() &&
                sample[1] == 0xBB.toByte() &&
                sample[2] == 0xBF.toByte()
            ) return Charsets.UTF_8
            if (sample.size >= 2 && sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) return Charsets.UTF_16LE
            if (sample.size >= 2 && sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) return Charsets.UTF_16BE

            // 2. BOM-less UTF-16 heuristic (many zero bytes on even or odd positions)
            if (sample.size >= 64) {
                var zeroEven = 0
                var zeroOdd = 0
                val checkN = minOf(sample.size, 1024)
                for (i in 0 until checkN) {
                    if (sample[i] == 0.toByte()) {
                        if (i % 2 == 0) zeroEven++ else zeroOdd++
                    }
                }
                if (zeroOdd > checkN / 6 && zeroEven < checkN / 20) return Charsets.UTF_16LE
                if (zeroEven > checkN / 6 && zeroOdd < checkN / 20) return Charsets.UTF_16BE
            }

            // 3. Trim incomplete trailing UTF-8 character at sample cut boundary
            val safeUtf8End = trimIncompleteUtf8Tail(sample)
            val utf8Decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val strictUtf8 = runCatching {
                utf8Decoder.decode(ByteBuffer.wrap(sample, 0, safeUtf8End))
                true
            }.getOrDefault(false)
            if (strictUtf8) return Charsets.UTF_8

            // 4. Statistical CJK readability scoring for non-strict / GBK / GB18030 / Big5 files
            val candidates = listOfNotNull(
                Charsets.UTF_8,
                runCatching { Charset.forName("GB18030") }.getOrNull(),
                runCatching { Charset.forName("GBK") }.getOrNull(),
                runCatching { Charset.forName("Big5") }.getOrNull()
            ).distinct()

            return candidates.maxByOrNull { cs -> scoreDecodedText(sample, safeUtf8End, cs) } ?: Charsets.UTF_8
        }

        private fun trimIncompleteUtf8Tail(bytes: ByteArray): Int {
            var end = bytes.size
            // Walk back at most 4 bytes to drop any incomplete leading or continuation bytes
            val minEnd = (end - 4).coerceAtLeast(0)
            var idx = end - 1
            var contCount = 0
            while (idx >= minEnd) {
                val b = bytes[idx].toInt() and 0xFF
                when {
                    b and 0x80 == 0 -> return end // Ends on pure ASCII byte -> completely safe
                    b and 0xC0 == 0x80 -> {
                        contCount++
                        idx--
                    }
                    else -> {
                        val expectedLen = when {
                            b and 0xE0 == 0xC0 -> 2
                            b and 0xF0 == 0xE0 -> 3
                            b and 0xF8 == 0xF0 -> 4
                            else -> 1
                        }
                        val actualLen = contCount + 1
                        return if (actualLen == expectedLen) end else idx
                    }
                }
            }
            return end
        }

        private fun scoreDecodedText(bytes: ByteArray, len: Int, charset: Charset): Int {
            val decoded = String(bytes, 0, len, charset)
            var score = 0
            for (ch in decoded) {
                when {
                    ch == '\uFFFD' -> score -= 40
                    ch in '\u4E00'..'\u9FFF' -> score += 5
                    ch == '。' || ch == '，' || ch == '“' || ch == '”' || ch == '！' || ch == '？' || ch == '、' -> score += 8
                    ch in ' '..'~' || ch == '\n' || ch == '\r' || ch == '\t' -> score += 1
                    ch.code < 0x20 -> score -= 10
                    else -> score -= 1
                }
            }
            return score
        }
    }
}
