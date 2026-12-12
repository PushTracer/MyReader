package com.myreader

import com.myreader.feature.word.DocxAlignment
import com.myreader.feature.word.DocxBlock
import com.myreader.feature.word.DocxEngine
import com.myreader.feature.word.WordDraft
import com.myreader.feature.word.WordSaveGuard
import com.myreader.feature.word.atomicWordWrite
import com.myreader.feature.word.sameContent
import com.myreader.feature.word.wordRevision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class WordProtectionTest {
    @get:Rule val temp = TemporaryFolder()

    private val photo = byteArrayOf(1, 2, 3, 4)
    private fun fixture(body: String): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { out ->
            fun put(name: String, data: ByteArray) {
                out.putNextEntry(ZipEntry(name))
                out.write(data)
                out.closeEntry()
            }
            put("word/document.xml", """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><w:body>$body<w:sectPr/></w:body></w:document>""".toByteArray())
            put("word/_rels/document.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="pic" Target="media/photo.png"/></Relationships>""".toByteArray())
            put("word/media/photo.png", photo)
            put("word/styles.xml", "<styles/>".toByteArray())
        }
    }

    private fun File.xml() = ZipFile(this).use { zip ->
        zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().use { it.readText() }
    }

    @Test fun mixedRunsAndTableKeepTheirPropertiesAcrossReorderingAndFurtherEdits() = runBlocking {
        val file = fixture("""<w:p><w:r><w:rPr><w:color w:val="AABBCC"/></w:rPr><w:t>red</w:t></w:r>
            <w:r><w:drawing><a:blip r:embed="pic"/></w:drawing></w:r>
            <w:hyperlink><w:r><w:rPr><w:i/></w:rPr><w:t>blue</w:t></w:r></w:hyperlink></w:p>
            <w:tbl><w:tr><w:tc><w:tcPr><w:shd w:fill="CAFEEE"/></w:tcPr>
            <w:p><w:r><w:t>old</w:t></w:r></w:p></w:tc></w:tr></w:tbl>""")
        val parsed = DocxEngine.parseDocx(file).getOrThrow()
        val text = parsed[0] as DocxBlock.Paragraph
        assertEquals("redblue", text.text)
        val cell = (parsed[2] as DocxBlock.Table).copy(rows = listOf(listOf(" new\n\t& ")))
        val desired = listOf(cell, text.copy(text = "REDblue"), parsed[1])
        val saved = DocxEngine.saveVerified(desired, file, file, file.wordRevision()).getOrThrow()
        assertTrue(desired.sameContent(saved.blocks))
        val next = saved.blocks.toMutableList()
        next[1] = (next[1] as DocxBlock.Paragraph).copy(isUnderline = true)
        DocxEngine.saveDocx(next, file, file).getOrThrow()
        val xml = file.xml()
        assertTrue(xml.contains("AABBCC") && xml.contains("CAFEEE"))
        val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(xml.byteInputStream())
        val word = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        val elements = document.getElementsByTagNameNS(word, "*")
        val relevant = (0 until elements.length).mapNotNull { index ->
            val node = elements.item(index)
            when (node.localName) {
                "drawing", "hyperlink", "sectPr" -> node.localName
                "t" -> node.textContent.takeIf { it == "RED" || it == "blue" }
                else -> null
            }
        }
        assertEquals(listOf("RED", "drawing", "hyperlink", "blue", "sectPr"), relevant)
        assertEquals("blue", document.getElementsByTagNameNS(word, "hyperlink").item(0).textContent)
        assertArrayEquals(photo, DocxEngine.loadEmbeddedImageBytes(file, "photo.png"))
        assertTrue(next.sameContent(DocxEngine.parseDocx(file).getOrThrow()))
    }

    @Test fun deletingTextLeavesItsInlinePictureInOrder() = runBlocking {
        val file = fixture("""<w:p><w:r><w:t>discard</w:t><w:drawing><a:blip r:embed="pic"/></w:drawing></w:r></w:p>
            <w:p><w:r><w:t>keep</w:t></w:r></w:p>""")
        val desired = DocxEngine.parseDocx(file).getOrThrow().drop(1)
        DocxEngine.saveDocx(desired, file, file).getOrThrow()
        assertTrue(desired.sameContent(DocxEngine.parseDocx(file).getOrThrow()))
        assertFalse(file.xml().contains("discard"))
    }

    @Test fun formattingCanBeSetAndRemovedWithoutInsertingBulletCharacters() = runBlocking {
        val file = temp.newFile()
        val p = DocxBlock.Paragraph(text = " a\tb\nc ", headingLevel = 2, isBold = true,
            isItalic = true, isUnderline = true, isBullet = true, alignment = DocxAlignment.RIGHT)
        DocxEngine.saveDocx(listOf(p), null, file).getOrThrow()
        val parsed = DocxEngine.parseDocx(file).getOrThrow()
        assertTrue(listOf(p).sameContent(parsed))
        ZipFile(file).use { assertTrue(it.getEntry("word/numbering.xml") != null) }
        val plain = DocxBlock.Paragraph(text = p.text, originalParagraphIndex = 0)
        DocxEngine.saveDocx(listOf(plain), file, file).getOrThrow()
        assertTrue(listOf(plain).sameContent(DocxEngine.parseDocx(file).getOrThrow()))
    }

    @Test fun failedVerificationOrInterruptedWritePreservesOriginalAndCleansTemporaryFile() = runBlocking {
        val file = fixture("<w:p/>")
        val original = file.readBytes()
        val invalid = listOf(DocxBlock.Paragraph(text = "bad", headingLevel = 99))
        assertTrue(DocxEngine.saveDocx(invalid, file, file).isFailure)
        assertTrue(runCatching {
            atomicWordWrite<Unit>(file) { staged ->
                staged.writeText("partial")
                throw IOException("no space")
            }
        }.isFailure)
        assertArrayEquals(original, file.readBytes())
        assertEquals(listOf(file), temp.root.listFiles()?.toList())
    }

    @Test fun simultaneousWriteToSamePathIsRejectedAndFailureReleasesGuard() {
        val file = temp.newFile()
        var entered = false
        val outer = runCatching {
            WordSaveGuard.run<Unit>(file) {
                val nested = runCatching {
                    WordSaveGuard.run(File(temp.root, "./" + file.name)) { entered = true }
                }
                assertTrue(nested.isFailure)
                throw IOException("interrupted")
            }
        }
        assertTrue(outer.exceptionOrNull() is IOException)
        assertFalse(entered)
        WordSaveGuard.run(file) { entered = true }
        assertTrue(entered)
    }

    @Test fun staleDraftAndStaleSaveNeverReplaceNewerDocument() = runBlocking {
        val file = fixture("<w:p/>")
        val revision = file.wordRevision()
        val blocks = listOf(DocxBlock.Paragraph(text = "draft"), DocxBlock.Table(rows = listOf(listOf(""))))
        val draft = WordDraft(temp.root, "book", file.path)
        draft.store(revision, blocks)
        assertEquals(blocks, draft.load(revision))
        DocxEngine.saveDocx(listOf(DocxBlock.Paragraph(text = "elsewhere")), null, file).getOrThrow()
        val changed = file.wordRevision()
        assertNotEquals(revision, changed)
        assertNull(draft.load(changed))
        assertTrue(DocxEngine.saveVerified(blocks, file, file, revision).isFailure)
        assertEquals(changed, file.wordRevision())
        draft.store(revision, null)
        assertNull(draft.load(revision))
    }

    @Test fun oversizedXmlAndBrokenSourceCannotOverwriteACopy() = runBlocking {
        val big = fixture(" ".repeat(8 * 1024 * 1024))
        assertTrue(DocxEngine.parseDocx(big).isFailure)
        val copy = temp.newFile().apply { writeText("original") }
        for (source in listOf(big, temp.newFile(), File(temp.root, "missing.docx"))) {
            assertTrue(DocxEngine.saveDocx(listOf(DocxBlock.Paragraph(text = "x")), source, copy).isFailure)
            assertEquals("original", copy.readText())
        }
    }
}
