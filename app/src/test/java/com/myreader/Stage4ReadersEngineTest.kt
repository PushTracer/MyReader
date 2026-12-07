package com.myreader

import com.myreader.core.storage.LocalLibraryManager
import com.myreader.feature.audio.AudiobookEngine
import com.myreader.feature.comic.ComicArchiveEngine
import com.myreader.feature.pdf.PdfRenderEngine
import com.myreader.feature.pdf.PdfSpreadLogic
import com.myreader.feature.pdf.PdfStructureEngine
import com.myreader.feature.reader.ChineseScriptConverter
import com.myreader.feature.reader.ChineseScriptMode
import com.myreader.feature.reader.EpubRichBlock
import com.myreader.feature.reader.TextBookEngine
import com.myreader.feature.reader.TtsPluginConfig
import com.myreader.feature.video.AbLoopState
import com.myreader.feature.video.VideoPlayerHelpers
import com.myreader.feature.word.DocxBlock
import com.myreader.feature.word.DocxEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class Stage4ReadersEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pdfOutlinesSearchSpreadAndTileMathWork() {
        val rawStream = "BT /F1 12 Tf 72 720 Td (Hello Stage4 PDF) Tj ET".toByteArray(Charsets.ISO_8859_1)
        val compressed = ByteArrayOutputStream().use { out ->
            val deflater = Deflater()
            deflater.setInput(rawStream)
            deflater.finish()
            val buf = ByteArray(256)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                out.write(buf, 0, n)
            }
            deflater.end()
            out.toByteArray()
        }

        val pdfText = buildString {
            append("%PDF-1.4\n")
            append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /Outlines 5 0 R >>\nendobj\n")
            append("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
            append("3 0 obj\n<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>\nendobj\n")
            append("4 0 obj\n<< /Length ${compressed.size} /Filter /FlateDecode >>\nstream\n")
        }
        val tail = buildString {
            append("\nendstream\nendobj\n")
            append("5 0 obj\n<< /First 6 0 R >>\nendobj\n")
            append("6 0 obj\n<< /Title (Chapter One) /Dest [3 0 R /Fit] /First 7 0 R >>\nendobj\n")
            append("7 0 obj\n<< /Title (Section 1.1) /Dest [3 0 R /Fit] >>\nendobj\n")
            append("%%EOF\n")
        }
        val pdfBytes = pdfText.toByteArray(Charsets.ISO_8859_1) + compressed + tail.toByteArray(Charsets.ISO_8859_1)

        val outlines = PdfStructureEngine.extractOutlines(pdfBytes)
        assertEquals(2, outlines.size)
        assertEquals("Chapter One", outlines[0].title)
        assertEquals(0, outlines[0].depth)
        assertEquals("Section 1.1", outlines[1].title)
        assertEquals(1, outlines[1].depth)

        val pageTexts = PdfStructureEngine.extractPageTexts(pdfBytes)
        assertEquals(1, pageTexts.size)
        assertTrue(pageTexts[0].contains("Hello Stage4 PDF"))

        val hits = PdfStructureEngine.searchPages(pageTexts, "Stage4")
        assertEquals(1, hits.size)
        assertEquals(0, hits[0].pageIndex)

        // Cover-alone spread logic
        assertEquals(1, PdfSpreadLogic.stepForNext(0, 5, coverAlone = true))
        assertFalse(PdfSpreadLogic.hasSecondPage(0, 5, coverAlone = true))
        assertEquals(2, PdfSpreadLogic.stepForNext(1, 5, coverAlone = true))
        assertTrue(PdfSpreadLogic.hasSecondPage(1, 5, coverAlone = true))
        assertEquals(0, PdfSpreadLogic.prevPage(1, coverAlone = true))

        // Viewport tile transform at 2.0x centered zoom
        val tile = PdfRenderEngine.computeTileMatrixValues(
            pageWidth = 500,
            pageHeight = 800,
            viewportWidth = 1000,
            viewportHeight = 1600,
            zoom = 2.0f,
            panX = 40f,
            panY = -20f
        )
        assertEquals(4.0f, tile.scale, 0.001f)
        assertEquals(-460f, tile.translateX, 0.01f)
        assertEquals(-820f, tile.translateY, 0.01f)
    }

    @Test
    fun epubTocFormatsCustomRegexAndScriptConversionWork() = runBlocking {
        val spineMap = mapOf("OEBPS/ch1.xhtml" to 0, "OEBPS/ch2.xhtml" to 1)
        val ncx = """
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/">
              <navMap>
                <navPoint id="p1" playOrder="1">
                  <navLabel><text>第一卷</text></navLabel>
                  <content src="ch1.xhtml"/>
                  <navPoint id="p1a" playOrder="2">
                    <navLabel><text>第一节</text></navLabel>
                    <content src="ch1.xhtml#s1"/>
                  </navPoint>
                </navPoint>
              </navMap>
            </ncx>
        """.trimIndent()
        val ncxToc = TextBookEngine.parseNcxToc(ncx, "OEBPS", spineMap)
        assertEquals(2, ncxToc.size)
        assertEquals(0, ncxToc[0].depth)
        assertEquals(1, ncxToc[1].depth)

        val navHtml = """
            <html><body>
              <nav epub:type="toc">
                <ol>
                  <li><a href="ch1.xhtml">序言</a>
                    <ol><li><a href="ch2.xhtml">正文开始</a></li></ol>
                  </li>
                </ol>
              </nav>
            </body></html>
        """.trimIndent()
        val navToc = TextBookEngine.parseNavXhtmlToc(navHtml, "OEBPS", spineMap)
        assertEquals(listOf("序言" to 0, "正文开始" to 1), navToc.map { it.title to it.chapterIndex })

        val richBlocks = TextBookEngine.extractEpubRichBlocks(
            """<html><body><h1>标题</h1><blockquote>名言引用</blockquote><p><b>粗体段落</b><img src="images/pic.jpg" alt="图"/></p></body></html>""",
            baseDir = "OEBPS"
        )
        assertTrue(richBlocks.any { it is EpubRichBlock.Paragraph && it.isHeading })
        assertTrue(richBlocks.any { it is EpubRichBlock.Paragraph && it.isQuote })
        assertTrue(richBlocks.any { it is EpubRichBlock.Image && it.entryName == "OEBPS/images/pic.jpg" })

        val txtFile = tempFolder.newFile("custom.txt")
        txtFile.writeText("§001 初见\n内容一\n§002 再会\n内容二\n", Charsets.UTF_8)
        val txtEngine = TextBookEngine(txtFile, isEpub = false)
        val chapters = txtEngine.openAndIndex(customChapterRegex = "^§\\d+.*$")
        assertEquals(2, chapters.size)
        assertEquals("§001 初见", chapters[0].title)

        val trad = ChineseScriptConverter.convert("书签与阅读设置", ChineseScriptMode.TRADITIONAL)
        assertTrue(trad.contains("書") && trad.contains("閱讀"))
        val simp = ChineseScriptConverter.convert(trad, ChineseScriptMode.SIMPLIFIED)
        assertEquals("书签与阅读设置", simp)
    }

    @Test
    fun comicFolderStoredRar4AndAutoCropBoundsWork() {
        val dir = tempFolder.newFolder("manga_dir")
        val fakeImg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        File(dir, "page10.jpg").writeBytes(fakeImg)
        File(dir, "page2.jpg").writeBytes(fakeImg)
        val scanned = ComicArchiveEngine.scanDirectoryImages(dir)
        assertEquals(listOf("page2.jpg", "page10.jpg"), scanned.map { it.name })
        assertEquals(2, ComicArchiveEngine.countPages(dir))
        assertArrayEquals(fakeImg, ComicArchiveEngine.extractFirstImageBytes(dir))

        val cbrBytes = buildStoredRar4("01.jpg", fakeImg)
        val rarEntries = ComicArchiveEngine.parseStoredRar4Entries(cbrBytes)
        assertEquals(1, rarEntries.size)
        assertEquals("01.jpg", rarEntries[0].name)
        assertEquals(fakeImg.size.toLong(), rarEntries[0].size)

        val bounds = PdfRenderEngine.findContentBounds(width = 100, height = 100, step = 1) { y, row ->
            for (x in row.indices) {
                row[x] = if (x in 25..75 && y in 20..80) 0xFF101010.toInt() else 0xFFFFFFFF.toInt()
            }
            row
        }
        assertNotNull(bounds)
        assertTrue(bounds!!.left >= 15 && bounds.right <= 85)
    }

    @Test
    fun docxEmbeddedImageAndIncrementalSavePreserveHeadersAndStyles() = runBlocking {
        val docXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                        xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                        xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <w:body>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:rPr><w:b/><w:sz w:val="40"/></w:rPr><w:t>标题</w:t></w:r></w:p>
                <w:p><w:r><w:t>旧正文</w:t></w:r></w:p>
                <w:p><w:r><w:drawing><a:blip r:embed="rIdImg"/></w:drawing></w:r></w:p>
                <w:sectPr><w:headerReference w:type="default" r:id="rIdHdr"/></w:sectPr>
              </w:body>
            </w:document>""".trimIndent()
        val relsXml = """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
            <Relationship Id="rIdImg" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/demo.jpg"/>
            <Relationship Id="rIdHdr" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header1.xml"/>
            </Relationships>""".trimIndent()
        val fakeJpg = byteArrayOf(1, 2, 3, 4)

        val docxFile = tempFolder.newFile("sample.docx")
        ZipOutputStream(FileOutputStream(docxFile)).use { zos ->
            fun add(name: String, data: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
            add("word/document.xml", docXml.toByteArray(Charsets.UTF_8))
            add("word/_rels/document.xml.rels", relsXml.toByteArray(Charsets.UTF_8))
            add("word/header1.xml", "<w:hdr/>".toByteArray(Charsets.UTF_8))
            add("word/media/demo.jpg", fakeJpg)
        }

        val parsed = DocxEngine.parseDocx(docxFile).getOrThrow()
        assertTrue(parsed.any { it is DocxBlock.Image && it.mediaName == "demo.jpg" })
        assertArrayEquals(fakeJpg, DocxEngine.loadEmbeddedImageBytes(docxFile, "demo.jpg"))

        val updatedBlocks = parsed.map { b ->
            if (b is DocxBlock.Paragraph && b.text == "旧正文") b.copy(text = "新正文") else b
        }
        val savedOut = tempFolder.newFile("saved.docx")
        DocxEngine.saveDocx(updatedBlocks, docxFile, savedOut).getOrThrow()

        ZipFile(savedOut).use { zf ->
            val savedXml = zf.getInputStream(zf.getEntry("word/document.xml")).use { String(it.readBytes(), Charsets.UTF_8) }
            assertTrue(savedXml.contains("新正文"))
            assertTrue(savedXml.contains("w:sz w:val=\"40\"") || savedXml.contains("sz w:val=\"40\""))
            assertTrue(savedXml.contains("sectPr"))
            assertNotNull(zf.getEntry("word/header1.xml"))
            assertNotNull(zf.getEntry("word/media/demo.jpg"))
        }
    }

    @Test
    fun videoAssConversionAbLoopAndAudioChplTtsPluginWork() {
        val ass = """
            [Script Info]
            Title: Demo
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.20,0:00:03.50,Default,,0,0,0,,{\pos(10,20)}你好\N世界
        """.trimIndent()
        val vtt = VideoPlayerHelpers.assToVtt(ass)
        assertTrue(vtt.startsWith("WEBVTT"))
        assertTrue(vtt.contains("00:00:01.200 --> 00:00:03.500"))
        assertTrue(vtt.contains("你好\n世界"))
        assertFalse(vtt.contains("pos("))

        val delayed = VideoPlayerHelpers.shiftVttTimestamps(vtt, 500L)
        assertTrue(delayed.contains("00:00:01.700 --> 00:00:04.000"))

        val loop = AbLoopState(pointA = 5000L, pointB = 12000L)
        assertNull(loop.shouldLoopBack(8000L))
        assertEquals(5000L, loop.shouldLoopBack(12100L))

        val chplBytes = buildM4bChplBox(listOf("序章" to 0L, "第一章" to 65_000L))
        val audioChapters = AudiobookEngine.parseM4bChapters(chplBytes)
        assertEquals(2, audioChapters.size)
        assertEquals("序章", audioChapters[0].title)
        assertEquals(0L, audioChapters[0].startMs)
        assertEquals("第一章", audioChapters[1].title)
        assertEquals(65_000L, audioChapters[1].startMs)

        assertTrue(TtsPluginConfig.isValidPluginUrl("https://tts.example.com/api"))
        assertFalse(TtsPluginConfig.isValidPluginUrl("ftp://invalid"))
        val jsonPayload = TtsPluginConfig.buildPluginRequestJson(
            "测试文本",
            TtsPluginConfig(endpoint = "https://tts.example.com/api", voice = "zh-CN-YunxiNeural", rate = 1.2f)
        )
        assertTrue(jsonPayload.contains("zh-CN-YunxiNeural"))
        assertTrue(jsonPayload.contains("测试文本"))

        // Verify LocalLibraryManager natural comparator compatibility
        assertTrue(LocalLibraryManager.NaturalNameComparator.compare("ep2.mp3", "ep10.mp3") < 0)
    }

    private fun buildStoredRar4(filename: String, payload: ByteArray): ByteArray {
        fun block(type: Int, flags: Int, body: ByteArray, extra: ByteArray = ByteArray(0)): ByteArray {
            val headSize = 7 + body.size
            val withoutCrc = ByteBuffer.allocate(5 + body.size).order(ByteOrder.LITTLE_ENDIAN)
                .put(type.toByte())
                .putShort(flags.toShort())
                .putShort(headSize.toShort())
                .put(body)
                .array()
            val crc = (CRC32().apply { update(withoutCrc) }.value and 0xFFFF).toInt()
            return ByteBuffer.allocate(2 + withoutCrc.size + extra.size).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(crc.toShort())
                .put(withoutCrc)
                .put(extra)
                .array()
        }

        val nameBytes = filename.toByteArray(Charsets.UTF_8)
        val payloadCrc = CRC32().apply { update(payload) }.value.toInt()
        val fileBody = ByteBuffer.allocate(25 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(payload.size)
            .putInt(payload.size)
            .put(0.toByte())
            .putInt(payloadCrc)
            .putInt(0)
            .put(29.toByte())
            .put(0x30.toByte())
            .putShort(nameBytes.size.toShort())
            .putInt(0)
            .put(nameBytes)
            .array()

        return byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00) +
            block(0x73, 0, ByteArray(6)) +
            block(0x74, 0x8000, fileBody, payload) +
            block(0x7B, 0x4000, ByteArray(0))
    }

    private fun buildM4bChplBox(entries: List<Pair<String, Long>>): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(1) // version 1
        body.write(byteArrayOf(0, 0, 0)) // flags
        body.write(byteArrayOf(0, 0, 0, 0)) // reserved
        body.write(entries.size and 0xFF)
        for ((title, startMs) in entries) {
            val start100ns = startMs * 10_000L
            body.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(start100ns).array())
            val tBytes = title.toByteArray(Charsets.UTF_8)
            body.write(tBytes.size and 0xFF)
            body.write(tBytes)
        }
        val boxLen = 8 + body.size()
        return ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(boxLen).array() +
            "chpl".toByteArray(Charsets.US_ASCII) +
            body.toByteArray()
    }
}
