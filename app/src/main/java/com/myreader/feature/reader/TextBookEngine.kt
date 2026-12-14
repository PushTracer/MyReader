package com.myreader.feature.reader

import com.myreader.core.storage.ReaderArchive
import com.myreader.core.storage.ReaderDocument
import com.myreader.core.storage.readBoundedBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class TocEntry(
    val title: String,
    val chapterIndex: Int,
    val depth: Int = 0
)

sealed interface EpubRichBlock {
    data class Paragraph(
        val text: String,
        val isHeading: Boolean = false,
        val isBold: Boolean = false,
        val isItalic: Boolean = false,
        val isQuote: Boolean = false,
        val headingLevel: Int = 0
    ) : EpubRichBlock

    data class Image(
        val entryName: String,
        val alt: String = ""
    ) : EpubRichBlock
}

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
    val snippet: String,
    val charOffset: Int = 0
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
class TextBookEngine(
    private val file: File,
    private val isEpub: Boolean,
    private val document: ReaderDocument? = null
) {

    var detectedCharset: Charset = Charsets.UTF_8
        private set

    var chapters: List<BookChapterRef> = emptyList()
        private set

    var tocEntries: List<TocEntry> = emptyList()
        private set

    private val defaultChapterRegex = Regex(
        """^\s*(第[零一二三四五六七八九十百千万两0-9]{1,8}[章节回卷集部篇节][^\n]{0,40}|Chapter\s+\d+[^\n]{0,40}|序章[^\n]{0,30}|楔子[^\n]{0,30}|尾声[^\n]{0,30}|番外[^\n]{0,30})\s*$""",
        RegexOption.IGNORE_CASE
    )

    suspend fun openAndIndex(
        overrideCharset: Charset? = null,
        customChapterRegex: String? = null
    ): List<BookChapterRef> = withContext(Dispatchers.IO) {
        if (isEpub) {
            val (spine, toc) = indexEpubWithToc()
            chapters = spine
            tocEntries = toc
        } else {
            val custom = customChapterRegex?.trim()?.takeIf { it.isNotEmpty() }?.let { pat ->
                runCatching { Regex(pat, RegexOption.IGNORE_CASE) }.getOrNull()
            }
            chapters = indexTxt(overrideCharset, custom ?: defaultChapterRegex)
            tocEntries = chapters.map { TocEntry(it.title, it.index, 0) }
        }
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

    suspend fun loadEpubRichBlocks(
        chapterIndex: Int,
        purifyRules: List<PurificationRule> = emptyList()
    ): List<EpubRichBlock> = withContext(Dispatchers.IO) {
        val ref = chapters.getOrNull(chapterIndex) ?: return@withContext emptyList()
        val entryName = ref.epubEntryName ?: return@withContext emptyList()
        runCatching {
            ReaderArchive.open(file, document).use { zip ->
                val entry = zip.getEntry(entryName) ?: return@use emptyList()
                val html = zip.getInputStream(entry).use { it.readBoundedBytes(MAX_CHAPTER_BYTES).toString(Charsets.UTF_8) }
                val baseDir = entryName.substringBeforeLast('/', "")
                extractEpubRichBlocks(html, baseDir).mapNotNull { block ->
                    when (block) {
                        is EpubRichBlock.Image -> block
                        is EpubRichBlock.Paragraph -> {
                            val purified = applyPurification(block.text, purifyRules).trim()
                            if (purified.isEmpty()) null else block.copy(text = purified)
                        }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun loadEpubImageBytes(entryName: String): ByteArray? = withContext(Dispatchers.IO) {
        if (entryName.isBlank() || entryName.contains("..")) return@withContext null
        runCatching {
            ReaderArchive.open(file, document).use { zip ->
                val entry = zip.getEntry(entryName) ?: return@use null
                if (entry.isDirectory || entry.size > MAX_IMAGE_BYTES) return@use null
                zip.getInputStream(entry).use { it.readBoundedBytes(MAX_IMAGE_BYTES) }
            }
        }.getOrNull()
    }

    suspend fun searchText(
        query: String,
        maxHits: Int = 50,
        purifyRules: List<PurificationRule> = emptyList()
    ): List<TextSearchHit> = withContext(Dispatchers.IO) {
        val needle = query.trim()
        if (needle.isEmpty() || maxHits <= 0) return@withContext emptyList()
        val limit = maxHits.coerceAtMost(50)
        val hits = mutableListOf<TextSearchHit>()
        val chapterSnapshot = chapters
        for (chap in chapterSnapshot) {
            ensureActive()
            if (hits.size >= limit) break
            val content = loadChapterContent(chap.index, purifyRules)
            ensureActive()
            var fromIndex = 0
            while (hits.size < limit && fromIndex <= content.length - needle.length) {
                ensureActive()
                val pos = content.indexOf(needle, startIndex = fromIndex, ignoreCase = true)
                if (pos < 0) break
                val start = (pos - 22).coerceAtLeast(0)
                val end = (pos + needle.length + 38).coerceAtMost(content.length)
                val snippet = content.substring(start, end)
                    .replace('\r', ' ')
                    .replace('\n', ' ')
                    .trim()
                val prefix = if (start > 0) "…" else ""
                val suffix = if (end < content.length) "…" else ""
                hits.add(
                    TextSearchHit(
                        chapterIndex = chap.index,
                        chapterTitle = chap.title,
                        snippet = "$prefix$snippet$suffix",
                        charOffset = pos
                    )
                )
                fromIndex = pos + needle.length
            }
        }
        hits
    }

    private fun indexTxt(
        overrideCharset: Charset? = null,
        activeRegex: Regex = defaultChapterRegex
    ): List<BookChapterRef> {
        if (document == null && (!file.exists() || file.length() == 0L)) {
            return listOf(BookChapterRef(0, "正文", 0L, 0L))
        }
        detectedCharset = overrideCharset ?: openText().use(::detectCharset)
        val found = mutableListOf<Pair<String, Long>>()

        // Stream line-by-line tracking exact byte positions
        val totalLen = openText().use { input ->
            val buf = ByteArray(64 * 1024)
            var fileOffset = 0L
            val lineBytes = java.io.ByteArrayOutputStream(256)
            var lineStartOffset = 0L

            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                for (i in 0 until read) {
                    val b = buf[i]
                    if (b == '\n'.code.toByte()) {
                        if (lineBytes.size() in 2..140) {
                            val lineStr = lineBytes.toByteArray().toString(detectedCharset).trim()
                            if (activeRegex.matches(lineStr)) {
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
            fileOffset
        }
        if (totalLen == 0L) return listOf(BookChapterRef(0, "正文", 0L, 0L))

        if (found.isEmpty()) {
            // Slice cleanly on newline boundaries (~28KB each) so multi-byte characters are NEVER split!
            val chunkSize = 28 * 1024L
            val refs = mutableListOf<BookChapterRef>()
            openText().use { input ->
                var pos = 0L
                var idx = 0
                while (pos < totalLen) {
                    var end = (pos + chunkSize).coerceAtMost(totalLen)
                    if (end < totalLen) {
                        input.skipExactly(end - pos)
                        var scanned = 0
                        while (scanned < 2048 && end < totalLen) {
                            val ch = input.read()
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
        DataInputStream(openText()).use { input ->
            input.skipExactly(startOffset)
            input.readFully(bytes)
        }
        return bytes.toString(detectedCharset)
            .replace("\uFEFF", "")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
    }

    private fun openText(): InputStream = (document?.openStream() ?: file.inputStream()).buffered()

    private fun InputStream.skipExactly(count: Long) {
        var remaining = count
        var buffer: ByteArray? = null
        while (remaining > 0) {
            val skipped = try { skip(remaining) } catch (_: IOException) { 0L }
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val scratch = buffer ?: ByteArray(16 * 1024).also { buffer = it }
                val read = read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (read < 0) throw EOFException("文件在阅读期间发生变化")
                remaining -= read
            }
        }
    }

    private fun indexEpubWithToc(): Pair<List<BookChapterRef>, List<TocEntry>> {
        return runCatching {
            ReaderArchive.open(file, document).use { zip ->
                val containerEntry = zip.getEntry("META-INF/container.xml")
                val opfPath = if (containerEntry != null) {
                    val xml = zip.getInputStream(containerEntry).use { it.readBoundedBytes(MAX_METADATA_BYTES).toString(Charsets.UTF_8) }
                    val doc = Jsoup.parse(xml, "", org.jsoup.parser.Parser.xmlParser())
                    doc.selectFirst("rootfile")?.attr("full-path")
                } else null

                val opfEntry = opfPath?.let { zip.getEntry(it) }
                    ?: zip.entries().asSequence().firstOrNull { it.name.endsWith(".opf", ignoreCase = true) }

                if (opfEntry != null) {
                    val baseDir = opfEntry.name.substringBeforeLast('/', "")
                    val opfXml = zip.getInputStream(opfEntry).use { it.readBoundedBytes(MAX_METADATA_BYTES).toString(Charsets.UTF_8) }
                    val doc = Jsoup.parse(opfXml, "", org.jsoup.parser.Parser.xmlParser())

                    val manifestHref = mutableMapOf<String, String>()
                    val manifestMedia = mutableMapOf<String, String>()
                    var navHref: String? = null
                    var ncxHref: String? = null
                    doc.select("manifest > item").forEach { item ->
                        val id = item.attr("id")
                        val href = item.attr("href")
                        val media = item.attr("media-type")
                        val props = item.attr("properties")
                        manifestHref[id] = href
                        manifestMedia[id] = media
                        if ("nav" in props.split(Regex("""\s+"""))) navHref = href
                        if (media.equals("application/x-dtbncx+xml", ignoreCase = true)) ncxHref = href
                    }
                    val spineTocId = doc.selectFirst("spine")?.attr("toc").orEmpty()
                    if (ncxHref == null && spineTocId.isNotBlank()) {
                        ncxHref = manifestHref[spineTocId]
                    }

                    val spineHrefs = doc.select("spine > itemref").mapNotNull { ref ->
                        manifestHref[ref.attr("idref")]
                    }

                    if (spineHrefs.isNotEmpty()) {
                        val spineEntries = spineHrefs.map { href ->
                            resolveZipPath(baseDir, href.substringBefore('#'))
                        }
                        val spineIndexByPath = HashMap<String, Int>(spineEntries.size)
                        spineEntries.forEachIndexed { idx, p -> spineIndexByPath.putIfAbsent(p, idx) }

                        val parsedToc = buildList {
                            // Prefer EPUB 3 nav.xhtml first, then fallback to EPUB 2 toc.ncx
                            val navEntryPath = navHref?.let { resolveZipPath(baseDir, it.substringBefore('#')) }
                            val navEntry = navEntryPath?.let { zip.getEntry(it) }
                            if (navEntry != null) {
                                val navHtml = zip.getInputStream(navEntry).use { it.readBoundedBytes(MAX_METADATA_BYTES).toString(Charsets.UTF_8) }
                                val navBase = navEntry.name.substringBeforeLast('/', "")
                                addAll(parseNavXhtmlToc(navHtml, navBase, spineIndexByPath))
                            }
                            if (isEmpty() && ncxHref != null) {
                                val ncxEntryPath = resolveZipPath(baseDir, ncxHref!!.substringBefore('#'))
                                val ncxEntry = zip.getEntry(ncxEntryPath)
                                if (ncxEntry != null) {
                                    val ncxXml = zip.getInputStream(ncxEntry).use { it.readBoundedBytes(MAX_METADATA_BYTES).toString(Charsets.UTF_8) }
                                    val ncxBase = ncxEntry.name.substringBeforeLast('/', "")
                                    addAll(parseNcxToc(ncxXml, ncxBase, spineIndexByPath))
                                }
                            }
                        }

                        val titleByChapter = parsedToc.groupBy { it.chapterIndex }
                            .mapValues { (_, list) -> list.first().title }

                        val refs = spineEntries.mapIndexed { idx, cleanEntry ->
                            val title = titleByChapter[idx] ?: chapterTitle(zip, cleanEntry, idx)
                            BookChapterRef(idx, title, epubEntryName = cleanEntry)
                        }
                        val finalToc = if (parsedToc.isNotEmpty()) parsedToc else refs.map { TocEntry(it.title, it.index, 0) }
                        return@use refs to finalToc
                    }
                }

                // Fallback: collect all xhtml/html entries in alphabetical order
                val refs = zip.entries().asSequence()
                    .filter { !it.isDirectory && (it.name.endsWith(".xhtml") || it.name.endsWith(".html") || it.name.endsWith(".htm")) }
                    .sortedBy { it.name }
                    .mapIndexed { idx, entry ->
                        val title = chapterTitle(zip, entry.name, idx)
                        BookChapterRef(idx, title, epubEntryName = entry.name)
                    }.toList()
                refs to refs.map { TocEntry(it.title, it.index, 0) }
            }
        }.getOrElse { emptyList<BookChapterRef>() to emptyList() }.let { (refs, toc) ->
            if (refs.isEmpty()) throw IOException("无法解析 EPUB，目录为空、损坏或超出读取上限")
            refs to toc.ifEmpty { refs.map { TocEntry(it.title, it.index, 0) } }
        }
    }

    private fun chapterTitle(zip: ReaderArchive, entryName: String, index: Int): String =
        (if (document == null) runCatching { extractHtmlTitle(zip, entryName) }.getOrNull() else null) ?: "第 ${index + 1} 章"

    private fun extractHtmlTitle(zip: ReaderArchive, entryName: String): String? {
        val entry = zip.getEntry(entryName) ?: return null
        if (entry.size > MAX_METADATA_BYTES) return null
        val html = zip.getInputStream(entry).use { it.readBoundedBytes(MAX_METADATA_BYTES).toString(Charsets.UTF_8) }
        val doc = Jsoup.parse(html)
        val heading = doc.selectFirst("h1, h2, h3, title")?.text()?.trim()
        return heading?.takeIf { it.isNotBlank() && it.length <= 60 }
    }

    private fun readEpubChapter(entryName: String): String {
        return runCatching {
            ReaderArchive.open(file, document).use { zip ->
                val entry = zip.getEntry(entryName) ?: return@use ""
                val html = zip.getInputStream(entry).use { it.readBoundedBytes(MAX_CHAPTER_BYTES).toString(Charsets.UTF_8) }
                extractEpubParagraphs(html)
            }
        }.getOrElse { error ->
            if (error is IOException) "（本章读取失败，文件损坏或超过 4 MiB 上限）" else ""
        }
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
        private const val MAX_METADATA_BYTES = 2 * 1024 * 1024
        private const val MAX_CHAPTER_BYTES = 4 * 1024 * 1024
        private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024

        private val EPUB_BLOCK_TAGS = setOf(
            "p", "h1", "h2", "h3", "h4", "h5", "h6",
            "div", "li", "blockquote", "pre", "section", "article", "tr", "dt", "dd"
        )

        fun extractEpubParagraphs(html: String): String {
            val doc = Jsoup.parse(html)
            doc.select("script, style, nav, svg").remove()
            val body = doc.body() ?: return doc.text().trim()
            val out = mutableListOf<String>()

            fun hasDescendantBlock(el: Element): Boolean {
                for (child in el.children()) {
                    val tag = child.tagName().lowercase()
                    if (tag in EPUB_BLOCK_TAGS || hasDescendantBlock(child)) return true
                }
                return false
            }

            fun collectFromContainer(container: Element) {
                val inlineBuf = StringBuilder()
                fun flushInline() {
                    val text = inlineBuf.toString().replace(Regex("\\s+"), " ").trim()
                    inlineBuf.clear()
                    if (text.isNotEmpty()) out.add(text)
                }
                for (node: Node in container.childNodes()) {
                    when (node) {
                        is TextNode -> inlineBuf.append(node.text())
                        is Element -> {
                            val tag = node.tagName().lowercase()
                            when {
                                tag == "br" -> flushInline()
                                tag in EPUB_BLOCK_TAGS -> {
                                    flushInline()
                                    if (hasDescendantBlock(node)) {
                                        collectFromContainer(node)
                                    } else {
                                        val blockText = node.text().trim()
                                        if (blockText.isNotEmpty()) out.add(blockText)
                                    }
                                }
                                hasDescendantBlock(node) -> {
                                    flushInline()
                                    collectFromContainer(node)
                                }
                                else -> {
                                    val t = node.text()
                                    if (t.isNotBlank()) {
                                        if (inlineBuf.isNotEmpty() && !inlineBuf.last().isWhitespace() && !t.first().isWhitespace()) {
                                            inlineBuf.append(' ')
                                        }
                                        inlineBuf.append(t)
                                    }
                                }
                            }
                        }
                    }
                }
                flushInline()
            }

            collectFromContainer(body)
            return if (out.isNotEmpty()) out.joinToString("\n\n") else body.text().trim()
        }

        fun resolveZipPath(baseDir: String, rawRef: String): String {
            val cleaned = rawRef.substringBefore('#').substringBefore('?').replace('\\', '/').trim()
            val combined = if (baseDir.isBlank() || cleaned.startsWith('/')) cleaned.trimStart('/') else "$baseDir/$cleaned"
            val parts = ArrayList<String>()
            for (seg in combined.split('/')) {
                when (seg) {
                    "", "." -> {}
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                    else -> parts.add(seg)
                }
            }
            return parts.joinToString("/")
        }

        fun parseNcxToc(
            ncxXml: String,
            baseDir: String,
            spineIndexByPath: Map<String, Int>
        ): List<TocEntry> {
            val doc = Jsoup.parse(ncxXml, "", org.jsoup.parser.Parser.xmlParser())
            val out = mutableListOf<TocEntry>()

            fun walk(points: List<Element>, depth: Int) {
                for (pt in points) {
                    if (out.size >= 1500) break
                    val label = pt.select("> navLabel > text").text().trim()
                    val src = pt.selectFirst("> content")?.attr("src").orEmpty()
                    val resolved = resolveZipPath(baseDir, src)
                    val chIdx = spineIndexByPath[resolved]
                        ?: spineIndexByPath.entries.firstOrNull { it.key.endsWith("/$resolved") || resolved.endsWith("/${it.key}") }?.value
                    if (label.isNotEmpty() && chIdx != null) {
                        out.add(TocEntry(title = label, chapterIndex = chIdx, depth = depth))
                    }
                    val children = pt.children().filter { it.tagName().equals("navPoint", ignoreCase = true) }
                    if (children.isNotEmpty() && depth < 6) {
                        walk(children, depth + 1)
                    }
                }
            }

            val topPoints = doc.select("navMap > navPoint")
            walk(topPoints, 0)
            return out
        }

        fun parseNavXhtmlToc(
            navHtml: String,
            baseDir: String,
            spineIndexByPath: Map<String, Int>
        ): List<TocEntry> {
            val doc = Jsoup.parse(navHtml)
            val nav = doc.select("nav").firstOrNull { el ->
                val epubType = el.attr("epub:type") + " " + el.attr("type") + " " + el.attr("role")
                epubType.contains("toc", ignoreCase = true)
            } ?: doc.selectFirst("nav") ?: return emptyList()

            val out = mutableListOf<TocEntry>()

            fun walkOl(ol: Element, depth: Int) {
                for (li in ol.children()) {
                    if (!li.tagName().equals("li", ignoreCase = true) || out.size >= 1500) continue
                    val anchor = li.children().firstOrNull { it.tagName().equals("a", ignoreCase = true) }
                        ?: li.selectFirst("a")
                    val label = anchor?.text()?.trim().orEmpty()
                    val href = anchor?.attr("href").orEmpty()
                    if (label.isNotEmpty() && href.isNotEmpty()) {
                        val resolved = resolveZipPath(baseDir, href)
                        val chIdx = spineIndexByPath[resolved]
                            ?: spineIndexByPath.entries.firstOrNull { it.key.endsWith("/$resolved") || resolved.endsWith("/${it.key}") }?.value
                        if (chIdx != null) {
                            out.add(TocEntry(title = label, chapterIndex = chIdx, depth = depth))
                        }
                    }
                    for (sub in li.children()) {
                        if (sub.tagName().equals("ol", ignoreCase = true) && depth < 6) {
                            walkOl(sub, depth + 1)
                        }
                    }
                }
            }

            nav.children().filter { it.tagName().equals("ol", ignoreCase = true) }.forEach { walkOl(it, 0) }
            return out
        }

        fun extractEpubRichBlocks(html: String, baseDir: String): List<EpubRichBlock> {
            val doc = Jsoup.parse(html)
            doc.select("script, style, nav").remove()
            val body = doc.body() ?: return emptyList()
            val blocks = mutableListOf<EpubRichBlock>()

            fun walk(node: Node) {
                if (node is Element) {
                    val tag = node.tagName().lowercase()
                    when {
                        tag == "img" || tag == "image" -> {
                            val rawSrc = node.attr("src").ifBlank { node.attr("xlink:href") }.ifBlank { node.attr("href") }
                            if (rawSrc.isNotBlank() && !rawSrc.startsWith("data:") && !rawSrc.startsWith("http")) {
                                blocks.add(EpubRichBlock.Image(resolveZipPath(baseDir, rawSrc), node.attr("alt")))
                            }
                        }
                        tag in setOf("h1", "h2", "h3", "h4", "h5", "h6") -> {
                            val t = node.text().trim()
                            if (t.isNotEmpty()) {
                                val lvl = tag.substring(1).toIntOrNull() ?: 1
                                blocks.add(EpubRichBlock.Paragraph(t, isHeading = true, isBold = true, headingLevel = lvl))
                            }
                        }
                        tag == "blockquote" -> {
                            val t = node.text().trim()
                            if (t.isNotEmpty()) {
                                blocks.add(EpubRichBlock.Paragraph(t, isQuote = true))
                            }
                        }
                        tag == "table" -> {
                            val rowsText = node.select("tr").joinToString("\n") { tr ->
                                tr.select("th, td").joinToString(" | ") { it.text().trim() }
                            }.trim()
                            if (rowsText.isNotEmpty()) {
                                blocks.add(EpubRichBlock.Paragraph(rowsText))
                            }
                        }
                        tag in setOf("p", "li", "pre", "dt", "dd") -> {
                            // Emit inner images if present alongside text
                            node.select("img, image").forEach { imgEl ->
                                val rawSrc = imgEl.attr("src").ifBlank { imgEl.attr("xlink:href") }
                                if (rawSrc.isNotBlank() && !rawSrc.startsWith("data:") && !rawSrc.startsWith("http")) {
                                    blocks.add(EpubRichBlock.Image(resolveZipPath(baseDir, rawSrc), imgEl.attr("alt")))
                                }
                            }
                            val t = node.text().trim()
                            if (t.isNotEmpty()) {
                                val styleAttr = node.attr("style").lowercase()
                                val hasBold = node.selectFirst("b, strong") != null || styleAttr.contains("font-weight:bold") || styleAttr.contains("font-weight: 700")
                                val hasItalic = node.selectFirst("i, em") != null || styleAttr.contains("font-style:italic")
                                blocks.add(EpubRichBlock.Paragraph(t, isBold = hasBold, isItalic = hasItalic))
                            }
                        }
                        else -> {
                            for (child in node.childNodes()) walk(child)
                        }
                    }
                } else if (node is TextNode) {
                    val t = node.text().trim()
                    if (t.isNotEmpty() && node.parent() == body) {
                        blocks.add(EpubRichBlock.Paragraph(t))
                    }
                }
            }

            walk(body)
            return blocks
        }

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
        fun detectCharset(file: File): Charset =
            if (file.length() <= 0) Charsets.UTF_8 else file.inputStream().use(::detectCharset)

        private fun detectCharset(input: InputStream): Charset {
            val bytes = ByteArray(32 * 1024)
            var filled = 0
            while (filled < bytes.size) {
                val read = input.read(bytes, filled, bytes.size - filled)
                if (read < 0) break
                filled += read
            }
            if (filled == 0) return Charsets.UTF_8
            val sample = bytes.copyOf(filled)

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
