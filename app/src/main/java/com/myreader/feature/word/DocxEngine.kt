package com.myreader.feature.word

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

enum class DocxAlignment(val ooxmlVal: String, val label: String) {
    LEFT("left", "左对齐"),
    CENTER("center", "居中"),
    RIGHT("right", "右对齐")
}

sealed class DocxBlock {
    abstract val id: String

    data class Paragraph(
        override val id: String = UUID.randomUUID().toString(),
        val text: String,
        val headingLevel: Int = 0, // 0 = body, 1 = H1, 2 = H2, 3 = H3
        val isBold: Boolean = false,
        val isItalic: Boolean = false,
        val isUnderline: Boolean = false,
        val isBullet: Boolean = false,
        val alignment: DocxAlignment = DocxAlignment.LEFT
    ) : DocxBlock()

    data class Table(
        override val id: String = UUID.randomUUID().toString(),
        val rows: List<List<String>>
    ) : DocxBlock()
}

/**
 * Lightweight native OOXML (.docx) reader & writer:
 * - Zero heavy external libraries (uses built-in Android DOM XML + ZipFile).
 * - Preserves all original ZIP resources (styles, themes, media, headers/footers) when saving back.
 * - Also creates valid standalone `.docx` files readable by Microsoft Word & WPS.
 */
object DocxEngine {

    private const val W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

    suspend fun parseDocx(file: File): Result<List<DocxBlock>> = withContext(Dispatchers.IO) {
        runCatching {
            val blocks = mutableListOf<DocxBlock>()
            ZipFile(file).use { zip ->
                val docEntry = zip.getEntry("word/document.xml")
                    ?: error("不是有效的 .docx 文件（缺少 word/document.xml）")
                val xmlBytes = zip.getInputStream(docEntry).use { it.readBytes() }
                val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
                val bodyList = doc.getElementsByTagNameNS(W_NS, "body")
                val body = if (bodyList.length > 0) bodyList.item(0) else doc.documentElement

                val children = body.childNodes
                for (i in 0 until children.length) {
                    val node = children.item(i)
                    if (node.nodeType != Node.ELEMENT_NODE) continue
                    val el = node as Element
                    when (el.localName) {
                        "p" -> blocks.add(parseParagraph(el))
                        "tbl" -> {
                            val rows = parseTable(el)
                            if (rows.isNotEmpty()) blocks.add(DocxBlock.Table(rows = rows))
                        }
                    }
                }
            }
            if (blocks.isEmpty()) listOf(DocxBlock.Paragraph(text = "")) else blocks
        }
    }

    suspend fun saveDocx(
        blocks: List<DocxBlock>,
        sourceFile: File?,
        targetFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val newDocXml = buildDocumentXml(blocks).toByteArray(Charsets.UTF_8)
            val tempOut = File(targetFile.parentFile ?: File("."), "${targetFile.name}.tmp")
            tempOut.parentFile?.mkdirs()

            if (sourceFile != null && sourceFile.exists() && isValidZip(sourceFile)) {
                ZipFile(sourceFile).use { srcZip ->
                    ZipOutputStream(FileOutputStream(tempOut)).use { zos ->
                        val entries = srcZip.entries()
                        while (entries.hasMoreElements()) {
                            val entry = entries.nextElement()
                            if (entry.name == "word/document.xml") continue
                            zos.putNextEntry(ZipEntry(entry.name))
                            srcZip.getInputStream(entry).use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                        zos.putNextEntry(ZipEntry("word/document.xml"))
                        zos.write(newDocXml)
                        zos.closeEntry()
                    }
                }
            } else {
                writeMinimalStandaloneDocx(tempOut, newDocXml)
            }

            if (targetFile.exists()) targetFile.delete()
            if (!tempOut.renameTo(targetFile)) {
                tempOut.copyTo(targetFile, overwrite = true)
                tempOut.delete()
            }
            targetFile
        }
    }

    private fun parseParagraph(pEl: Element): DocxBlock.Paragraph {
        var headingLevel = 0
        var isBullet = false
        var alignment = DocxAlignment.LEFT
        var anyBold = false
        var anyItalic = false
        var anyUnderline = false
        val textSb = StringBuilder()

        val pPr = findFirstChild(pEl, "pPr")
        if (pPr != null) {
            val styleVal = findFirstChild(pPr, "pStyle")?.getAttributeNS(W_NS, "val")
                ?: findFirstChild(pPr, "pStyle")?.getAttribute("w:val").orEmpty()
            headingLevel = when {
                styleVal.contains("Heading1", true) || styleVal == "1" -> 1
                styleVal.contains("Heading2", true) || styleVal == "2" -> 2
                styleVal.contains("Heading3", true) || styleVal == "3" -> 3
                else -> 0
            }
            if (findFirstChild(pPr, "numPr") != null) isBullet = true
            val jc = findFirstChild(pPr, "jc")?.getAttributeNS(W_NS, "val")
                ?: findFirstChild(pPr, "jc")?.getAttribute("w:val").orEmpty()
            alignment = when (jc.lowercase()) {
                "center" -> DocxAlignment.CENTER
                "right" -> DocxAlignment.RIGHT
                else -> DocxAlignment.LEFT
            }
        }

        val children = pEl.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            if (node.localName == "r") {
                val rPr = findFirstChild(node, "rPr")
                if (rPr != null) {
                    if (findFirstChild(rPr, "b") != null) anyBold = true
                    if (findFirstChild(rPr, "i") != null) anyItalic = true
                    if (findFirstChild(rPr, "u") != null) anyUnderline = true
                }
                val rChildren = node.childNodes
                for (j in 0 until rChildren.length) {
                    val rc = rChildren.item(j) as? Element ?: continue
                    when (rc.localName) {
                        "t" -> textSb.append(rc.textContent)
                        "tab" -> textSb.append("    ")
                        "br" -> textSb.append("\n")
                    }
                }
            }
        }

        return DocxBlock.Paragraph(
            text = textSb.toString(),
            headingLevel = headingLevel,
            isBold = anyBold,
            isItalic = anyItalic,
            isUnderline = anyUnderline,
            isBullet = isBullet,
            alignment = alignment
        )
    }

    private fun parseTable(tblEl: Element): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val children = tblEl.childNodes
        for (i in 0 until children.length) {
            val tr = children.item(i) as? Element ?: continue
            if (tr.localName != "tr") continue
            val rowCells = mutableListOf<String>()
            val trKids = tr.childNodes
            for (j in 0 until trKids.length) {
                val tc = trKids.item(j) as? Element ?: continue
                if (tc.localName != "tc") continue
                val cellText = buildString {
                    val pList = tc.getElementsByTagNameNS(W_NS, "t")
                    for (k in 0 until pList.length) {
                        append(pList.item(k).textContent)
                    }
                }.trim()
                rowCells.add(cellText)
            }
            if (rowCells.isNotEmpty()) rows.add(rowCells)
        }
        return rows
    }

    private fun findFirstChild(parent: Element, localName: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val el = children.item(i) as? Element ?: continue
            if (el.localName == localName) return el
        }
        return null
    }

    private fun buildDocumentXml(blocks: List<DocxBlock>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<w:document xmlns:w="$W_NS"><w:body>""")
        for (block in blocks) {
            when (block) {
                is DocxBlock.Paragraph -> {
                    append("<w:p>")
                    append("<w:pPr>")
                    if (block.headingLevel in 1..3) {
                        append("""<w:pStyle w:val="Heading${block.headingLevel}"/>""")
                    }
                    if (block.alignment != DocxAlignment.LEFT) {
                        append("""<w:jc w:val="${block.alignment.ooxmlVal}"/>""")
                    }
                    append("</w:pPr>")

                    val displayText = if (block.isBullet && !block.text.startsWith("• ")) "• ${block.text}" else block.text
                    append("<w:r>")
                    append("<w:rPr>")
                    if (block.isBold || block.headingLevel in 1..3) append("<w:b/>")
                    if (block.isItalic) append("<w:i/>")
                    if (block.isUnderline) append("""<w:u w:val="single"/>""")
                    when (block.headingLevel) {
                        1 -> append("""<w:sz w:val="36"/>""")
                        2 -> append("""<w:sz w:val="30"/>""")
                        3 -> append("""<w:sz w:val="26"/>""")
                    }
                    append("</w:rPr>")
                    append("""<w:t xml:space="preserve">${escapeXml(displayText)}</w:t>""")
                    append("</w:r>")
                    append("</w:p>")
                }
                is DocxBlock.Table -> {
                    append("<w:tbl><w:tblPr><w:tblBorders>")
                    append("""<w:top w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""")
                    append("""<w:left w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""")
                    append("""<w:bottom w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""")
                    append("""<w:right w:val="single" w:sz="4" w:space="0" w:color="CCCCCC"/>""")
                    append("""<w:insideH w:val="single" w:sz="4" w:space="0" w:color="DDDDDD"/>""")
                    append("""<w:insideV w:val="single" w:sz="4" w:space="0" w:color="DDDDDD"/>""")
                    append("</w:tblBorders></w:tblPr>")
                    for (row in block.rows) {
                        append("<w:tr>")
                        for (cell in row) {
                            append("<w:tc><w:p><w:r><w:t xml:space=\"preserve\">${escapeXml(cell)}</w:t></w:r></w:p></w:tc>")
                        }
                        append("</w:tr>")
                    }
                    append("</w:tbl>")
                }
            }
        }
        append("</w:body></w:document>")
    }

    private fun writeMinimalStandaloneDocx(outFile: File, docXmlBytes: ByteArray) {
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            fun putText(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            putText(
                "[Content_Types].xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                    <Default Extension="xml" ContentType="application/xml"/>
                    <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                </Types>""".trimIndent()
            )
            putText(
                "_rels/.rels",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                </Relationships>""".trimIndent()
            )
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(docXmlBytes)
            zos.closeEntry()
        }
    }

    private fun isValidZip(file: File): Boolean = runCatching {
        ZipFile(file).use { true }
    }.getOrDefault(false)

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
