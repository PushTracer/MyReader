package com.myreader.feature.word

import com.myreader.core.storage.ReaderArchive
import com.myreader.core.storage.readBoundedBytes
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

internal const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
private const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
internal const val MAIN = "word/document.xml"
private const val RELS = "word/_rels/document.xml.rels"
private const val XML_LIMIT = 8 * 1024 * 1024

private fun xml(bytes: ByteArray): Document {
    // Android parsers do not all implement disallow-doctype-decl. Check UTF-8/16/32 before parsing.
    val markup = bytes.toString(Charsets.ISO_8859_1).replace("\u0000", "")
    require("<!DOCTYPE" !in markup && "<!ENTITY" !in markup) { "不支持含 DTD 的 Word 文档" }
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    }
    return factory.newDocumentBuilder().apply {
        setEntityResolver { _, _ -> error("不支持引用外部 XML") }
    }.parse(bytes.inputStream()).also { doc ->
        // Bound nesting before traversing hyperlinks, content controls or serializing the DOM.
        var node: Node = doc.documentElement
        var depth = 0
        while (true) {
            if (node.firstChild != null) {
                node = node.firstChild
                depth++
                require(depth <= 128) { "Word XML 层级过深" }
            } else {
                while (depth > 0 && node.nextSibling == null) {
                    node = node.parentNode
                    depth--
                }
                if (depth == 0) break
                node = node.nextSibling
            }
        }
    }
}

private fun ReaderArchive.part(name: String): Document? {
    val entry = getEntry(name) ?: return null
    val limit = if (name == MAIN) XML_LIMIT else 2 * 1024 * 1024
    require(entry.size <= limit) { "$name 解压后超过 ${limit / 1024 / 1024} MB，无法安全打开" }
    return xml(getInputStream(entry).use { it.readBoundedBytes(limit) })
}

private fun Document.encode(): ByteArray {
    val out = ByteArrayOutputStream()
    TransformerFactory.newInstance().newTransformer().apply {
        setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    }.transform(DOMSource(this), StreamResult(out))
    return out.toByteArray()
}

private fun Element.children(name: String? = null): List<Element> = buildList {
    var child = this@children.firstChild
    while (child != null) {
        if (child is Element && (name == null || child.namespaceURI == WORD && child.localName == name)) add(child)
        child = child.nextSibling
    }
}

private fun Element.child(name: String) = children(name).firstOrNull()
private fun Element.make(name: String) = ownerDocument.createElementNS(WORD, "w:$name")
private fun Element.add(name: String) = make(name).also { appendChild(it) }
private fun Element.ensure(name: String) = child(name) ?: make(name).also { insertBefore(it, firstChild) }
private fun Element.value() = getAttributeNS(WORD, "val")
private fun Element.setValue(value: String) = setAttributeNS(WORD, "w:val", value)
private fun Element.enabled(name: String) = child(name)?.value()?.lowercase()?.let {
    it !in listOf("0", "off", "false", "none")
} == true

private fun Element.runs(): List<Element> = children().flatMap {
    when (it.localName) {
        "r" -> listOf(it)
        "hyperlink", "smartTag", "ins", "sdt", "sdtContent", "fldSimple", "customXml", "moveTo" -> it.runs()
        else -> emptyList()
    }
}

private fun Element.tokens() = children().filter {
    it.namespaceURI == WORD && it.localName in listOf("t", "tab", "br", "cr")
}
private fun Element.tokenText() = when (localName) {
    "tab" -> "\t"
    "br", "cr" -> "\n"
    else -> textContent.orEmpty()
}
private fun Element.paragraph(index: Int): DocxBlock.Paragraph {
    val props = child("pPr")
    val runs = runs()
    val styles = runs.mapNotNull { it.child("rPr") }
    val heading = props?.child("pStyle")?.value()?.lowercase()?.removePrefix("heading")?.toIntOrNull()
    return DocxBlock.Paragraph(
        text = runs.flatMap { it.tokens() }.joinToString("") { it.tokenText() },
        headingLevel = heading?.takeIf { it in 1..3 } ?: 0,
        isBold = styles.any { it.enabled("b") },
        isItalic = styles.any { it.enabled("i") },
        isUnderline = styles.any { it.enabled("u") },
        isBullet = props?.child("numPr")?.let { it.child("numId")?.value() != "0" } == true,
        alignment = when (props?.child("jc")?.value()) {
            "center" -> DocxAlignment.CENTER
            "right", "end" -> DocxAlignment.RIGHT
            else -> DocxAlignment.LEFT
        },
        originalParagraphIndex = index
    )
}

private fun Element.writeText(text: String, before: Node? = null) {
    var start = 0
    fun segment(end: Int) {
        if (end <= start) return
        val t = make("t")
        t.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
        t.appendChild(ownerDocument.createTextNode(text.substring(start, end)))
        insertBefore(t, before)
    }
    for ((i, ch) in text.withIndex()) {
        if (ch == '\n' || ch == '\t') {
            segment(i)
            insertBefore(make(if (ch == '\t') "tab" else "br"), before)
            start = i + 1
        }
    }
    segment(text.length)
}

// Replace only the changed range. Keep runs, links, drawings and both styled ends in place.
private fun Element.editText(text: String) {
    val tokens = runs().flatMap { it.tokens() }
    if (tokens.isEmpty()) {
        if (text.isNotEmpty()) (runs().firstOrNull() ?: add("r")).writeText(text)
        return
    }
    val old = tokens.joinToString("") { it.tokenText() }
    if (old == text) return
    val start = old.commonPrefixWith(text).length
    val suffix = old.substring(start).commonSuffixWith(text.substring(start)).length
    val end = old.length - suffix
    var offset = 0
    var inserted = false
    for (token in tokens) {
        val chunk = token.tokenText()
        val next = offset + chunk.length
        val insert = !inserted && (next > start || next == start && (start == old.length || start == end))
        if (insert || offset < end && next > start) {
            val run = token.parentNode as Element
            if (offset >= end || next <= start) {
                run.writeText(text.substring(start, text.length - suffix), if (next <= start) token.nextSibling else token)
            } else {
                val replacement = chunk.take((start - offset).coerceAtLeast(0)) +
                    (if (insert) text.substring(start, text.length - suffix) else "") +
                    chunk.drop((end - offset).coerceAtLeast(0))
                run.writeText(replacement, token)
                run.removeChild(token)
            }
            inserted = true
        }
        offset = next
    }
}

private fun Element.editParagraph(p: DocxBlock.Paragraph, bulletId: () -> String) {
    val old = paragraph(0)
    if (old.copy(id = p.id, originalParagraphIndex = p.originalParagraphIndex) == p) return
    if (old.text != p.text) editText(p.text)
    if (old.headingLevel != p.headingLevel) {
        val props = ensure("pPr")
        if (p.headingLevel == 0) props.child("pStyle")?.let { props.removeChild(it) }
        else props.ensure("pStyle").setValue("Heading${p.headingLevel}")
    }
    if (old.alignment != p.alignment) {
        val props = ensure("pPr")
        (props.child("jc") ?: props.add("jc")).setValue(p.alignment.ooxmlVal)
    }
    if (old.isBullet != p.isBullet) {
        val props = ensure("pPr")
        props.child("numPr")?.let { props.removeChild(it) }
        if (p.isBullet) {
            val num = make("numPr")
            val after = props.children().firstOrNull {
                it.localName !in listOf("pStyle", "keepNext", "keepLines", "pageBreakBefore", "framePr", "widowControl")
            }
            props.insertBefore(num, after)
            num.add("ilvl").setValue("0")
            num.add("numId").setValue(bulletId())
        }
    }
    if (old.isBold == p.isBold && old.isItalic == p.isItalic && old.isUnderline == p.isUnderline) return
    val runs = runs().ifEmpty { listOf(add("r")) }
    for (run in runs) {
        fun toggle(name: String, was: Boolean, now: Boolean) {
            if (was == now) return
            val props = run.ensure("rPr")
            props.children(name).forEach { props.removeChild(it) }
            if (now) props.add(name).setValue(if (name == "u") "single" else "1")
        }
        toggle("b", old.isBold, p.isBold)
        toggle("i", old.isItalic, p.isItalic)
        toggle("u", old.isUnderline, p.isUnderline)
    }
}

private fun Element.cellText() = children("p").joinToString("\n") { it.paragraph(0).text }
private fun Element.rows() = children("tr").map { row -> row.children("tc").map { it.cellText() } }

private fun Element.editTable(table: DocxBlock.Table) {
    val rows = children("tr")
    if (rows.isEmpty()) {
        val borders = add("tblPr").add("tblBorders")
        for (side in listOf("top", "left", "bottom", "right", "insideH", "insideV")) {
            borders.add(side).apply {
                setValue("single")
                setAttributeNS(WORD, "w:sz", "4")
                setAttributeNS(WORD, "w:color", "CCCCCC")
            }
        }
        val grid = add("tblGrid")
        repeat(table.rows.maxOf { it.size }) { grid.add("gridCol") }
    }
    require(rows.size <= table.rows.size) { "无法无损缩减表格行数" }
    table.rows.forEachIndexed { i, row ->
        val tr = rows.getOrNull(i) ?: add("tr")
        val cells = tr.children("tc")
        require(cells.size <= row.size) { "无法无损缩减表格列数" }
        row.forEachIndexed { j, text ->
            val cell = cells.getOrNull(j) ?: tr.add("tc")
            if (cell.child("p") == null) cell.add("p")
            if (cell.cellText() != text) {
                val paragraphs = cell.children("p")
                val parts = text.split('\n', limit = paragraphs.size)
                for (extra in paragraphs.drop(parts.size)) {
                    require(extra.children().all { child ->
                        child.localName == "pPr" || child.localName == "r" && child.children().all {
                            it.localName in listOf("rPr", "t", "br", "cr", "tab")
                        }
                    }) { "单元格包含图片或域，无法安全合并段落" }
                    cell.removeChild(extra)
                }
                parts.forEachIndexed { k, part -> paragraphs[k].editText(part) }
            }
        }
    }
}

internal class DocxXml(private val zip: ReaderArchive?) {
    private val doc = if (zip == null) xml("""<w:document xmlns:w="$WORD"><w:body/></w:document>""".toByteArray())
        else zip.part(MAIN) ?: error("缺少 $MAIN")
    private val body = doc.documentElement.child("body") ?: error("缺少 Word 正文")
    private val relationships = zip?.part(RELS)
    private val media = relationships?.documentElement?.children().orEmpty()
        .filter { it.getAttribute("TargetMode") != "External" }
        .associate { it.getAttribute("Id") to it.getAttribute("Target").removePrefix("/").removePrefix("word/") }
    private val paragraphs = body.children("p")
    private val tables = body.children("tbl")
    private val images = mutableMapOf<String, Pair<Element, Element>>()
    private val originals = linkedMapOf<Element, List<DocxBlock>>()
    private val replacements = mutableMapOf<String, ByteArray>()
    private val bulletId by lazy { addNumbering() }

    val blocks: List<DocxBlock> = buildList {
        var pi = 0
        var ti = 0
        for (el in body.children()) {
            if (el.namespaceURI != WORD) continue
            val group = mutableListOf<DocxBlock>()
            when (el.localName) {
                "p" -> {
                    val p = el.paragraph(pi++)
                    val nodes = el.getElementsByTagNameNS("*", "*")
                    for (i in 0 until nodes.length) {
                        val node = nodes.item(i) as Element
                        val key = when (node.localName) {
                            "blip" -> "embed"
                            "imagedata" -> "id"
                            else -> continue
                        }
                        val rid = node.getAttributeNS(REL, key).ifBlank { node.getAttribute(key) }
                        val path = media[rid]?.takeIf { it.startsWith("media/") } ?: continue
                        if (zip?.getEntry("word/$path") == null) continue
                        var drawing = node
                        while (drawing.parentNode != el && drawing.parentNode?.localName != "r") {
                            drawing = drawing.parentNode as Element
                        }
                        val id = "image-${images.size}"
                        images[id] = el to drawing
                        group.add(DocxBlock.Image(id, path.removePrefix("media/")))
                    }
                    if (p.text.isNotEmpty() || group.isEmpty()) group.add(0, p)
                }
                "tbl" -> {
                    val rows = el.rows()
                    if (rows.isNotEmpty()) group.add(DocxBlock.Table("table-$ti", rows))
                    ti++
                }
            }
            if (group.isNotEmpty()) {
                originals[el] = group
                addAll(group)
            }
        }
        if (isEmpty()) add(DocxBlock.Paragraph(text = ""))
    }

    private fun DocxBlock.origin() = if (this is DocxBlock.Paragraph) "p-$originalParagraphIndex" else id

    fun patch(requested: List<DocxBlock>): Map<String, ByteArray> {
        // A caller may save the same pre-insertion snapshot twice. Its old indices are stale.
        // Still honor a permutation of identical-looking blocks with different hidden styles.
        if (zip != null && blocks.sameContent(requested)) {
            val sourceOrder = blocks.map { it.origin() }
            val editedOrder = requested.map { it.origin() }
            if (editedOrder == sourceOrder || editedOrder.toSet() != sourceOrder.toSet()) return emptyMap()
        }
        val order = mutableListOf<Element>()
        val attached = mutableSetOf<String>()
        val used = mutableSetOf<Element>()
        val positions = requested.mapIndexed { index, block -> block.id to index }.toMap()
        require(positions.size == requested.size) { "文档含重复内容标识" }
        // Leave inline pictures in their exact runs unless the edit separates them from their text.
        val origins = requested.mapIndexed { i, block -> block.origin() to i }.toMap()
        for (group in originals.values) {
            val pictures = group.filterIsInstance<DocxBlock.Image>()
            if (pictures.isEmpty()) continue
            val first = group.first()
            val start = origins[first.origin()] ?: -1
            val intact = start >= 0 && group.indices.all { i ->
                i == 0 || positions[group[i].id] == start + i
            } && (requested[start] as? DocxBlock.Paragraph)?.text != ""
            if (intact) {
                pictures.forEach { attached.add(it.id) }
            } else {
                for (picture in pictures) {
                    val drawing = images.getValue(picture.id).second
                    require(drawing.parentNode?.localName == "r") { "无法安全拆分复合图片" }
                    drawing.parentNode.removeChild(drawing)
                }
            }
        }
        val reservedTables = requested.filterIsInstance<DocxBlock.Table>().map { it.id }.toSet()
        for ((index, block) in requested.withIndex()) {
            when (block) {
                is DocxBlock.Paragraph -> {
                    val p = block.originalParagraphIndex?.let { paragraphs.getOrNull(it) } ?: body.make("p")
                    require(used.add(p)) { "原始段落索引重复，请重新打开文档" }
                    p.editParagraph(block) { bulletId }
                    order.add(p)
                }
                is DocxBlock.Table -> {
                    val id = block.id.removePrefix("table-").toIntOrNull()
                    val previous = blocks.getOrNull(index) as? DocxBlock.Table
                    val fallback = previous?.takeUnless { it.id in reservedTables }?.id?.removePrefix("table-")?.toIntOrNull()
                    val table = (id ?: fallback)?.let { tables.getOrNull(it) } ?: body.make("tbl")
                    require(used.add(table)) { "原始表格索引重复" }
                    if (table.rows() != block.rows) table.editTable(block)
                    order.add(table)
                }
                is DocxBlock.Image -> {
                    val (source, drawing) = images[block.id] ?: error("缺少原始图片，无法安全保存")
                    if (block.id in attached) {
                        if (used.add(source)) order.add(source)
                    } else {
                        val p = body.make("p")
                        p.add("r").appendChild(drawing)
                        order.add(p)
                    }
                }
            }
        }
        // Anchor unsupported body elements to the next surviving original, including final sectPr.
        val anchors = mutableMapOf<Element, MutableList<Element>>()
        var next = body.child("sectPr")
        for (el in body.children().asReversed()) {
            if (el in originals) {
                if (el in used) next = el
                else if (el.localName == "p") {
                    require(el.child("pPr")?.child("sectPr") == null) { "段落含分节符，无法安全删除" }
                }
                body.removeChild(el)
            } else if (el != next && next != null && next in used) {
                anchors.getOrPut(next) { mutableListOf() }.add(el)
                body.removeChild(el)
            }
        }
        val section = body.child("sectPr")
        for (element in order) {
            anchors[element]?.asReversed()?.forEach { body.insertBefore(it, section) }
            body.insertBefore(element, section)
        }
        replacements[MAIN] = doc.encode()
        return replacements
    }

    private fun addNumbering(): String {
        val name = "word/numbering.xml"
        val numbering = zip?.part(name) ?: xml("""<w:numbering xmlns:w="$WORD"/>""".toByteArray())
        val root = numbering.documentElement
        fun available(tag: String, attr: String) = ((root.children(tag).maxOfOrNull {
            it.getAttributeNS(WORD, attr).toIntOrNull() ?: 0
        } ?: 0) + 1).toString()
        val aid = available("abstractNum", "abstractNumId")
        val id = available("num", "numId")
        val definition = root.make("abstractNum")
        root.insertBefore(definition, root.child("num"))
        definition.setAttributeNS(WORD, "w:abstractNumId", aid)
        definition.add("lvl").apply {
            setAttributeNS(WORD, "w:ilvl", "0")
            add("numFmt").setValue("bullet")
            add("lvlText").setValue("•")
        }
        root.add("num").apply {
            setAttributeNS(WORD, "w:numId", id)
            add("abstractNumId").setValue(aid)
        }
        replacements[name] = numbering.encode()
        val rels = relationships ?: xml("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>""".toByteArray())
        val relRoot = rels.documentElement
        if (relRoot.children().none { it.getAttribute("Type") == "$REL/numbering" }) {
            val relation = rels.createElementNS(relRoot.namespaceURI, "Relationship")
            relation.setAttribute("Id", "rId" + java.util.UUID.randomUUID())
            relation.setAttribute("Type", "$REL/numbering")
            relation.setAttribute("Target", "numbering.xml")
            relRoot.appendChild(relation)
            replacements[RELS] = rels.encode()
        }
        val types = zip?.part(TYPES) ?: xml(DEFAULT_TYPES.toByteArray())
        val typesRoot = types.documentElement
        if (typesRoot.children().none { it.getAttribute("PartName") == "/$name" }) {
            val part = types.createElementNS(typesRoot.namespaceURI, "Override")
            part.setAttribute("PartName", "/$name")
            part.setAttribute("ContentType", "application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml")
            typesRoot.appendChild(part)
            replacements[TYPES] = types.encode()
        }
        return id
    }
}
