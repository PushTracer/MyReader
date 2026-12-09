package com.myreader.feature.ppt

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import com.myreader.core.memory.AppMemoryManager
import com.myreader.core.memory.MemoryTrimmable
import com.myreader.core.memory.SafeBitmapDecoder
import com.myreader.core.storage.ReaderArchive
import com.myreader.core.storage.ReaderDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

data class SlideRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
) {
    val isValid: Boolean get() = width > 0.01f && height > 0.01f
}

data class SlideTextParagraph(
    val text: String,
    val isBold: Boolean = false,
    val fontSizeSp: Float = 14f,
    val colorRgb: Long? = null,
    val centered: Boolean = false
)

sealed class SlideElement {
    abstract val rect: SlideRect?

    data class TextBox(
        override val rect: SlideRect?,
        val isTitle: Boolean,
        val paragraphs: List<SlideTextParagraph>
    ) : SlideElement()

    data class Picture(
        override val rect: SlideRect?,
        val mediaEntryName: String
    ) : SlideElement()

    data class Table(
        override val rect: SlideRect?,
        val rows: List<List<String>>
    ) : SlideElement()
}

data class PptxSlide(
    val index: Int,
    val title: String,
    val backgroundColorRgb: Long?,
    val elements: List<SlideElement>,
    val speakerNotes: String
)

data class PptxPresentation(
    val aspectRatio: Float, // width / height, e.g. 16f / 9f
    val slides: List<PptxSlide>
)

/**
 * Lightweight native OOXML (.pptx) presentation parser & lazy image cache.
 * Parses slide order, dimensions, positioned text shapes, embedded images, tables,
 * background fills, and speaker notes without bloated third-party office jars.
 */
class PptxEngine(private val file: File, private val document: ReaderDocument? = null) :
    Closeable, MemoryTrimmable {

    private var zipFile: ReaderArchive? = null
    @Volatile
    private var isClosed = false
    private val imageCache = LinkedHashMap<String, Bitmap>(16, 0.75f, true)
    private var cachedBytes: Long = 0L
    private val maxCacheBytes: Long = 24L * 1024L * 1024L

    init {
        AppMemoryManager.register(this)
    }

    override fun onTrimMemory(level: Int) {
        synchronized(this) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || level == 15) {
                imageCache.clear()
                cachedBytes = 0L
            } else {
                val targetBytes = maxCacheBytes / 2
                val it = imageCache.entries.iterator()
                while (cachedBytes > targetBytes && it.hasNext()) {
                    val eldest = it.next()
                    cachedBytes -= eldest.value.allocationByteCount
                    it.remove()
                }
            }
        }
    }

    @Synchronized
    private fun getCachedBitmap(key: String): Bitmap? = imageCache[key]?.takeIf { !it.isRecycled }

    @Synchronized
    private fun putCachedBitmap(key: String, bmp: Bitmap) {
        imageCache.remove(key)?.let { cachedBytes -= it.allocationByteCount }
        imageCache[key] = bmp
        cachedBytes += bmp.allocationByteCount
        val it = imageCache.entries.iterator()
        while (cachedBytes > maxCacheBytes && it.hasNext()) {
            val eldest = it.next()
            cachedBytes -= eldest.value.allocationByteCount
            it.remove()
        }
    }

    suspend fun parsePresentation(): Result<PptxPresentation> = withContext(Dispatchers.IO) {
        runCatching {
            val zip = ReaderArchive.open(file, document).also { zipFile = it }
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }

            // 1. Determine slide canvas EMU dimensions & ordered slide paths
            var slideW = 12_192_000L // default 16:9 (13.333 in)
            var slideH = 6_858_000L
            val orderedSlidePaths = mutableListOf<String>()

            val presEntry = zip.getEntry("ppt/presentation.xml")
            if (presEntry != null) {
                val presDoc = parseXml(factory, zip.getInputStream(presEntry).use { it.readBytes() })
                val sldSz = presDoc.getElementsByTagName("*").asList().firstOrNull { it.localName == "sldSz" }
                if (sldSz != null) {
                    sldSz.getAttribute("cx").toLongOrNull()?.takeIf { it > 0 }?.let { slideW = it }
                    sldSz.getAttribute("cy").toLongOrNull()?.takeIf { it > 0 }?.let { slideH = it }
                }

                val presRels = parseRelationships(factory, zip, "ppt/_rels/presentation.xml.rels")
                val sldIds = presDoc.getElementsByTagName("*").asList().filter { it.localName == "sldId" }
                for (sldId in sldIds) {
                    val rId = sldId.getAttributeNS(REL_NS, "id").ifBlank { sldId.getAttribute("r:id") }
                    val target = presRels[rId] ?: continue
                    val normalized = resolvePptPath("ppt", target)
                    if (zip.getEntry(normalized) != null) orderedSlidePaths.add(normalized)
                }
            }

            // Fallback: discover ppt/slides/slideN.xml sorted numerically
            if (orderedSlidePaths.isEmpty()) {
                val regex = Regex("""ppt/slides/slide(\d+)\.xml""")
                zip.entries().asSequence()
                    .mapNotNull { entry ->
                        val m = regex.matchEntire(entry.name) ?: return@mapNotNull null
                        m.groupValues[1].toInt() to entry.name
                    }
                    .sortedBy { it.first }
                    .forEach { orderedSlidePaths.add(it.second) }
            }

            require(orderedSlidePaths.isNotEmpty()) { "未在 .pptx 中找到有效幻灯片" }

            val aspect = (slideW.toFloat() / slideH.coerceAtLeast(1L).toFloat()).coerceIn(1.1f, 2.4f)
            val slides = orderedSlidePaths.mapIndexed { idx, slidePath ->
                parseSingleSlide(factory, zip, idx, slidePath, slideW, slideH)
            }

            PptxPresentation(aspectRatio = aspect, slides = slides)
        }
    }

    suspend fun loadSlideImage(mediaEntryName: String, maxEdgePx: Int = 1400): Bitmap? = withContext(Dispatchers.IO) {
        if (isClosed) return@withContext null
        getCachedBitmap(mediaEntryName)?.let { return@withContext it }
        val zip = zipFile ?: return@withContext null
        val entry = zip.getEntry(mediaEntryName) ?: return@withContext null
        if (entry.isDirectory || entry.size > MAX_IMAGE_BYTES) return@withContext null
        val bytes = runCatching {
            zip.getInputStream(entry).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_IMAGE_BYTES) return@use null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrNull() ?: return@withContext null

        val bmp = SafeBitmapDecoder.decodeByteArray(
            bytes = bytes,
            maxWidth = maxEdgePx,
            maxHeight = maxEdgePx,
            maxPixels = 3_000_000
        )
        if (bmp != null && !isClosed) putCachedBitmap(mediaEntryName, bmp)
        bmp
    }

    private fun parseSingleSlide(
        factory: DocumentBuilderFactory,
        zip: ReaderArchive,
        index: Int,
        slidePath: String,
        slideW: Long,
        slideH: Long
    ): PptxSlide {
        val entry = zip.getEntry(slidePath) ?: return PptxSlide(index, "第 ${index + 1} 页", null, emptyList(), "")
        val doc = parseXml(factory, zip.getInputStream(entry).use { it.readBytes() })

        val slideFileName = slidePath.substringAfterLast('/')
        val relsPath = "ppt/slides/_rels/$slideFileName.rels"
        val rels = parseRelationships(factory, zip, relsPath)

        // Optional solid background fill
        var bgRgb: Long? = null
        val bgNode = doc.getElementsByTagName("*").asList().firstOrNull { it.localName == "bg" }
        if (bgNode != null) {
            val srgb = bgNode.getElementsByTagName("*").asList().firstOrNull { it.localName == "srgbClr" }
            bgRgb = parseHexRgb(srgb?.getAttribute("val"))
        }

        val elements = mutableListOf<SlideElement>()
        val spTree = doc.getElementsByTagName("*").asList().firstOrNull { it.localName == "spTree" }
        if (spTree != null) {
            val kids = spTree.childNodes
            for (i in 0 until kids.length) {
                val el = kids.item(i) as? Element ?: continue
                when (el.localName) {
                    "sp" -> parseTextShape(el, slideW, slideH)?.let { elements.add(it) }
                    "pic" -> parsePictureShape(el, rels, slideW, slideH)?.let { elements.add(it) }
                    "graphicFrame" -> parseTableShape(el, slideW, slideH)?.let { elements.add(it) }
                }
            }
        }

        val title = elements.filterIsInstance<SlideElement.TextBox>()
            .firstOrNull { it.isTitle }?.paragraphs?.firstOrNull()?.text
            ?: elements.filterIsInstance<SlideElement.TextBox>().firstOrNull()?.paragraphs?.firstOrNull()?.text
            ?: "第 ${index + 1} 页"

        // Speaker notes
        val notesTarget = rels.values.firstOrNull { it.contains("notesSlide", ignoreCase = true) }
        val notesText = if (notesTarget != null) {
            val notesPath = resolvePptPath("ppt/slides", notesTarget)
            extractNotesText(factory, zip, notesPath)
        } else ""

        return PptxSlide(
            index = index,
            title = title.take(50),
            backgroundColorRgb = bgRgb,
            elements = elements,
            speakerNotes = notesText
        )
    }

    private fun parseTextShape(sp: Element, slideW: Long, slideH: Long): SlideElement.TextBox? {
        val allDescendants = sp.getElementsByTagName("*").asList()
        val phType = allDescendants.firstOrNull { it.localName == "ph" }?.getAttribute("type").orEmpty()
        val isTitle = phType.equals("title", true) || phType.equals("ctrTitle", true)

        val rect = extractXfrmRect(sp, slideW, slideH)
        val paragraphs = mutableListOf<SlideTextParagraph>()

        val pNodes = allDescendants.filter { it.localName == "p" }
        for (p in pNodes) {
            val pKids = p.getElementsByTagName("*").asList()
            val pPr = pKids.firstOrNull { it.localName == "pPr" }
            val algn = pPr?.getAttribute("algn").orEmpty()
            val centered = algn.equals("ctr", true)

            var bold = isTitle
            var fontSize = if (isTitle) 24f else 14f
            var colorRgb: Long? = null
            val sb = StringBuilder()

            for (child in pKids) {
                when (child.localName) {
                    "rPr" -> {
                        if (child.getAttribute("b") == "1" || child.getAttribute("b").equals("true", true)) bold = true
                        child.getAttribute("sz").toIntOrNull()?.let { hundredthsPt ->
                            fontSize = (hundredthsPt / 100f).coerceIn(9f, 44f)
                        }
                        val clr = child.getElementsByTagName("*").asList().firstOrNull { it.localName == "srgbClr" }
                        parseHexRgb(clr?.getAttribute("val"))?.let { colorRgb = it }
                    }
                    "t" -> sb.append(child.textContent)
                    "br" -> sb.append("\n")
                }
            }
            val clean = sb.toString().trim()
            if (clean.isNotEmpty()) {
                paragraphs.add(
                    SlideTextParagraph(
                        text = clean,
                        isBold = bold,
                        fontSizeSp = fontSize,
                        colorRgb = colorRgb,
                        centered = centered
                    )
                )
            }
        }

        if (paragraphs.isEmpty()) return null
        return SlideElement.TextBox(rect = rect, isTitle = isTitle, paragraphs = paragraphs)
    }

    private fun parsePictureShape(
        pic: Element,
        rels: Map<String, String>,
        slideW: Long,
        slideH: Long
    ): SlideElement.Picture? {
        val blip = pic.getElementsByTagName("*").asList().firstOrNull { it.localName == "blip" } ?: return null
        val rId = blip.getAttributeNS(REL_NS, "embed").ifBlank { blip.getAttribute("r:embed") }
        val target = rels[rId] ?: return null
        val mediaEntry = resolvePptPath("ppt/slides", target)
        val rect = extractXfrmRect(pic, slideW, slideH)
        return SlideElement.Picture(rect = rect, mediaEntryName = mediaEntry)
    }

    private fun parseTableShape(frame: Element, slideW: Long, slideH: Long): SlideElement.Table? {
        val tbl = frame.getElementsByTagName("*").asList().firstOrNull { it.localName == "tbl" } ?: return null
        val rows = mutableListOf<List<String>>()
        val trs = tbl.getElementsByTagName("*").asList().filter { it.localName == "tr" }
        for (tr in trs) {
            val rowCells = mutableListOf<String>()
            val kids = tr.childNodes
            for (i in 0 until kids.length) {
                val tc = kids.item(i) as? Element ?: continue
                if (tc.localName != "tc") continue
                val text = tc.getElementsByTagName("*").asList()
                    .filter { it.localName == "t" }
                    .joinToString("") { it.textContent }
                    .trim()
                rowCells.add(text)
            }
            if (rowCells.isNotEmpty()) rows.add(rowCells)
        }
        if (rows.isEmpty()) return null
        return SlideElement.Table(rect = extractXfrmRect(frame, slideW, slideH), rows = rows)
    }

    private fun extractXfrmRect(el: Element, slideW: Long, slideH: Long): SlideRect? {
        val xfrm = el.getElementsByTagName("*").asList().firstOrNull { it.localName == "xfrm" } ?: return null
        val kids = xfrm.getElementsByTagName("*").asList()
        val off = kids.firstOrNull { it.localName == "off" } ?: return null
        val ext = kids.firstOrNull { it.localName == "ext" } ?: return null
        val x = off.getAttribute("x").toLongOrNull() ?: return null
        val y = off.getAttribute("y").toLongOrNull() ?: return null
        val cx = ext.getAttribute("cx").toLongOrNull() ?: return null
        val cy = ext.getAttribute("cy").toLongOrNull() ?: return null
        if (cx <= 0 || cy <= 0) return null
        return SlideRect(
            left = (x.toFloat() / slideW).coerceIn(0f, 0.98f),
            top = (y.toFloat() / slideH).coerceIn(0f, 0.98f),
            width = (cx.toFloat() / slideW).coerceIn(0.02f, 1f),
            height = (cy.toFloat() / slideH).coerceIn(0.02f, 1f)
        )
    }

    private fun extractNotesText(factory: DocumentBuilderFactory, zip: ReaderArchive, notesPath: String): String {
        val entry = zip.getEntry(notesPath) ?: return ""
        return runCatching {
            val doc = parseXml(factory, zip.getInputStream(entry).use { it.readBytes() })
            doc.getElementsByTagName("*").asList()
                .filter { it.localName == "t" }
                .map { it.textContent.trim() }
                .filter { it.isNotEmpty() && it.toIntOrNull() == null }
                .joinToString("\n")
        }.getOrDefault("")
    }

    private fun parseRelationships(
        factory: DocumentBuilderFactory,
        zip: ReaderArchive,
        relsPath: String
    ): Map<String, String> {
        val entry = zip.getEntry(relsPath) ?: return emptyMap()
        return runCatching {
            val doc = parseXml(factory, zip.getInputStream(entry).use { it.readBytes() })
            val map = mutableMapOf<String, String>()
            doc.getElementsByTagName("*").asList()
                .filter { it.localName == "Relationship" }
                .forEach { rel ->
                    val id = rel.getAttribute("Id")
                    val target = rel.getAttribute("Target")
                    if (id.isNotBlank() && target.isNotBlank()) map[id] = target
                }
            map
        }.getOrDefault(emptyMap())
    }

    private fun resolvePptPath(baseDir: String, target: String): String {
        if (target.startsWith("/")) return target.trimStart('/')
        val parts = (baseDir.split("/") + target.split("/")).filter { it.isNotEmpty() }
        val stack = ArrayDeque<String>()
        for (p in parts) {
            when (p) {
                "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(p)
            }
        }
        return stack.joinToString("/")
    }

    private fun parseHexRgb(hex: String?): Long? {
        val clean = hex?.trim()?.removePrefix("#") ?: return null
        if (clean.length != 6) return null
        val rgb = clean.toLongOrNull(16) ?: return null
        return 0xFF000000L or rgb
    }

    private fun parseXml(factory: DocumentBuilderFactory, bytes: ByteArray) =
        factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))

    private fun org.w3c.dom.NodeList.asList(): List<Element> {
        val out = ArrayList<Element>(length)
        for (i in 0 until length) {
            val n = item(i)
            if (n.nodeType == Node.ELEMENT_NODE) out.add(n as Element)
        }
        return out
    }

    override fun close() {
        isClosed = true
        AppMemoryManager.unregister(this)
        synchronized(this) {
            imageCache.clear()
            cachedBytes = 0L
        }
        runCatching { zipFile?.close() }
        zipFile = null
    }

    companion object {
        private const val MAX_IMAGE_BYTES = 24L * 1024L * 1024L
        private const val REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    }
}
